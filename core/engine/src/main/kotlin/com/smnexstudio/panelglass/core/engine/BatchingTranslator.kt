package com.smnexstudio.panelglass.core.engine

import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.Rect
import com.smnexstudio.panelglass.core.data.repo.SfxCacheRepository
import com.smnexstudio.panelglass.core.model.ContextPair
import com.smnexstudio.panelglass.core.model.EngineException
import com.smnexstudio.panelglass.core.model.EngineFailure
import com.smnexstudio.panelglass.core.model.EngineId
import com.smnexstudio.panelglass.core.model.Lang
import com.smnexstudio.panelglass.core.model.RegionItem
import com.smnexstudio.panelglass.core.model.RegionKind
import com.smnexstudio.panelglass.core.model.SfxCacheEntry
import com.smnexstudio.panelglass.core.model.SfxMode
import com.smnexstudio.panelglass.core.model.TextNorm
import com.smnexstudio.panelglass.core.model.TextRegion
import com.smnexstudio.panelglass.core.model.TranslateConfig
import com.smnexstudio.panelglass.core.model.TranslateRequest
import com.smnexstudio.panelglass.core.model.TranslationCacheIdentity
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import java.io.ByteArrayOutputStream
import javax.inject.Inject
import javax.inject.Singleton
import kotlin.math.ceil
import kotlin.math.sqrt

/**
 * One image's worth of regions to translate. [crops] are padded crops by region index: for SFX regions (read by a
 * vision engine from a montage) and for every [TextRegion.unread] region (the engine reads the lettering itself).
 */
class TranslateJob(
    val imageId: String,
    val cfg: TranslateConfig,
    val regions: List<TextRegion>,
    val crops: Map<Int, Bitmap> = emptyMap(),
    val priorContext: List<ContextPair> = emptyList(),
    /** Page size in pixels for the quality gate's bounds check; 0 when unknown (a viewport snapshot). */
    val pageWidth: Int = 0,
    val pageHeight: Int = 0,
    /**
     * Send without waiting [BatchingTranslator.WINDOW_MS] for other images to share the call: someone is watching this
     * one (the reader's viewport, a Studio page), and nothing else is coming to join it.
     */
    val immediate: Boolean = false,
)

/** A region's translation, what the engine read when unread, and why the quality gate held it for review. */
class Reading(val text: String, val source: String?, val reviewReasons: List<String> = emptyList())

/**
 * The translate stage. Resolves SFX through dictionary → cache → engine, de-duplicates by
 * normalised text, and folds several images' regions into one engine call (cap [MAX_ITEMS])
 * because cloud latency is round-trip-dominated; the on-device model gets one image per call
 * because there the cost is tokens in a small cache, not round trips. Rate limits back
 * off automatically; every other failure surfaces typed — the engine the user picked is never
 * swapped for another behind their back. A caller cancelled while waiting withdraws its items, and
 * a batch nobody waits for any more is cancelled instead of running on and holding the engine.
 */
@Singleton
class BatchingTranslator @Inject constructor(
    private val registry: EngineRegistry,
    private val sfxDictionary: SfxDictionary,
    private val sfxCache: SfxCacheRepository,
) {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    private class Pending(
        val item: RegionItem, val crop: Bitmap?, val src: Lang, val tgt: Lang, val glossary: Map<String, String>, val context: List<ContextPair>,
        /** The engine reads [crop] itself; [item] has no text. */
        val read: Boolean = false,
        /** The user's notes for this series ([TranslateConfig.notes]); items with other notes never share a call. */
        val notes: String = "",
        val corrections: Map<String, String> = emptyMap(),
        val bbox: com.smnexstudio.panelglass.core.model.IntRect? = null,
        val pageWidth: Int = 0,
        val pageHeight: Int = 0,
    ) {
        val result = CompletableDeferred<Reading>()
        /** Set when the caller stopped waiting; the batch it was flushed into is cancelled once every member is. */
        @Volatile var withdrawn = false
        @Volatile var batch: Batch? = null
    }

    private class Batch(val members: List<Pending>) {
        @Volatile var job: Job? = null
        fun abandoned() = members.all { it.withdrawn }
    }

    private class Lane(val engineId: EngineId) {
        val items = ArrayList<Pending>()
        var flushJob: Job? = null
    }

    /** Lanes are keyed by the full notes, not a hash of them: two series must never share a call. */
    private data class LaneKey(val engineId: EngineId, val src: Lang, val tgt: Lang, val notes: String)

    private val lanes = HashMap<LaneKey, Lane>()
    private val lock = Mutex()

    /** Returns one translated string per region; null means "leave this region alone". */
    suspend fun translate(job: TranslateJob): List<String?> = translateReading(job).map { it?.text }

    /** As [translate], with what the engine read for [TextRegion.unread] regions. */
    suspend fun translateReading(job: TranslateJob): List<Reading?> {
        val cfg = job.cfg
        val out = arrayOfNulls<Reading>(job.regions.size)
        val pending = ArrayList<Pair<Int, Pending>>()

        // Tier 1 + 2 for SFX, and duplicate collapsing across the image. The cache variant carries the engine,
        // selected model, glossary and effective notes: a sound effect rendered by Gemma under one set of reader
        // instructions is not silently reused after switching to Gemini or editing those instructions.
        val sfxVariant = TranslationCacheIdentity.sfxVariant(cfg)
        val sfxKeys = job.regions.mapIndexedNotNull { i, r -> if (r.kind == RegionKind.SFX) i to TextNorm.sfxKey(r.text) else null }
        val cached = sfxCache.lookup(sfxKeys.map { SfxCacheEntry.keyOf(it.second, cfg.src, cfg.tgt, sfxVariant) }.toSet())
        val local = HashMap<String, Pending>()
        for ((i, region) in job.regions.withIndex()) {
            // Nothing could read an unreadable region: it is erased, never sent.
            if (region.text.isBlank() || region.unreadable) continue
            if (region.unread) {
                // Nothing to look up or de-duplicate: every unread region has the same placeholder text.
                val crop = job.crops[i] ?: continue
                val role = TranslationQuality.roleOf(region)
                pending += i to Pending(
                    RegionItem(0, job.imageId, region.kind, "", order = i, role = role, maxChars = TranslationQuality.maxChars(role, region.text)),
                    crop, cfg.src, cfg.tgt, cfg.glossary, job.priorContext, read = true, notes = cfg.notes,
                    corrections = cfg.corrections, bbox = region.bbox, pageWidth = job.pageWidth, pageHeight = job.pageHeight,
                )
                continue
            }
            // Structured name/place labels are deterministic into Arabic. Sending them to Gemma let
            // it expand one mention, drop half an A.K.A. caption, or borrow a name from context;
            // the quality gate could flag that, but Studio still letters a needs-review bubble.
            // Do not gate this on cfg.src: a Studio series imported before its source language was
            // set can still say JA while every caption on the page is English, and then the
            // deterministic path never ran. The label shape itself is the evidence. It also runs
            // before exact-correction memory: a correction saved from an earlier bad label would
            // otherwise replay that label forever despite the fix.
            if (cfg.tgt == Lang.AR) {
                NameMemory.labelTranslation(region.text, region.kind, cfg.glossary, cfg.notes)?.let { label ->
                    out[i] = Reading(label, null)
                    continue
                }
            }
            // The reader's own correction of this exact line: answered from memory, no engine, no tokens.
            TranslationQuality.exactCorrection(cfg.corrections, region.text)?.let { corrected ->
                out[i] = Reading(corrected, null)
                continue
            }
            if (region.kind == RegionKind.SFX) {
                if (cfg.sfxMode == SfxMode.SKIP) continue
                val norm = TextNorm.sfxKey(region.text)
                val hit = sfxDictionary.lookup(region.text, cfg.src, cfg.tgt) ?: cached[SfxCacheEntry.keyOf(norm, cfg.src, cfg.tgt, sfxVariant)]
                if (hit != null) { out[i] = Reading(hit, null); continue }
            }
            val role = TranslationQuality.roleOf(region)
            val dedupeKey = region.kind.name + "|" + role.name + "|" + (if (region.kind == RegionKind.SFX) TextNorm.sfxKey(region.text) else region.text.trim())
            val p = local.getOrPut(dedupeKey) {
                Pending(
                    RegionItem(0, job.imageId, region.kind, region.text.trim(), order = i, role = role, maxChars = TranslationQuality.maxChars(role, region.text)),
                    job.crops[i], cfg.src, cfg.tgt, cfg.glossary, job.priorContext, notes = cfg.notes,
                    corrections = cfg.corrections, bbox = region.bbox, pageWidth = job.pageWidth, pageHeight = job.pageHeight,
                )
            }
            pending += i to p
        }
        if (pending.isEmpty()) return out.toList()

        val mine = pending.map { it.second }.distinct()
        enqueue(cfg.engineId, mine, job.immediate)
        try {
            for ((i, p) in pending) out[i] = p.result.await()
        } catch (e: CancellationException) {
            withdraw(cfg.engineId, mine)
            throw e
        }

        // Tier 3 results feed the SFX cache so the next chapter costs nothing.
        val store = HashMap<String, String>()
        for ((i, _) in pending) {
            val r = out[i] ?: continue
            if (job.regions[i].kind != RegionKind.SFX || r.text.isBlank()) continue
            val read = if (job.regions[i].unread) r.source?.takeIf { it.isNotBlank() } ?: continue else job.regions[i].text
            store[SfxCacheEntry.keyOf(TextNorm.sfxKey(read), cfg.src, cfg.tgt, sfxVariant)] = r.text
        }
        sfxCache.store(store)
        return out.toList()
    }

    /** One lane per engine, language pair and notes: a call carries one set of notes. */
    private fun laneKey(engineId: EngineId, first: Pending) = LaneKey(engineId, first.src, first.tgt, first.notes)

    private suspend fun enqueue(engineId: EngineId, items: List<Pending>, immediate: Boolean) {
        val laneKey = laneKey(engineId, items.first())
        lock.withLock {
            val lane = lanes.getOrPut(laneKey) { Lane(engineId) }
            lane.items += items
            val images = lane.items.map { it.item.imageId }.toSet().size
            // A call carries at most MAX_ITEMS: everything that must go now goes in as many calls as it takes. Before,
            // one call went and the rest waited for a timer that had just been cancelled (a page of over 60 regions
            // hung until the watchdog).
            if (immediate || images >= imagesPerCall(engineId)) {
                while (lane.items.isNotEmpty()) flushLocked(laneKey, lane)
            } else {
                while (lane.items.size >= MAX_ITEMS) flushLocked(laneKey, lane)
                if (lane.items.isNotEmpty() && lane.flushJob == null) {
                    lane.flushJob = scope.launch {
                        delay(WINDOW_MS)
                        lock.withLock { lanes[laneKey]?.let { while (it.items.isNotEmpty()) flushLocked(laneKey, it) } }
                    }
                }
            }
        }
    }

    private fun flushLocked(laneKey: LaneKey, lane: Lane) {
        val members = ArrayList(lane.items.take(MAX_ITEMS))
        lane.items.subList(0, members.size).clear()
        lane.flushJob?.cancel(); lane.flushJob = null
        if (lane.items.isEmpty()) lanes.remove(laneKey)
        val batch = Batch(members)
        members.forEach { it.batch = batch }
        batch.job = scope.launch { runBatch(lane.engineId, members) }
    }

    /** The caller went away: unsent items leave the lane, and a running batch with no waiter left is cancelled. */
    private suspend fun withdraw(engineId: EngineId, items: List<Pending>) {
        val laneKey = laneKey(engineId, items.first())
        lock.withLock {
            lanes[laneKey]?.let { lane ->
                lane.items.removeAll(items.toSet())
                if (lane.items.isEmpty()) { lane.flushJob?.cancel(); lanes.remove(laneKey) }
            }
        }
        for (p in items) {
            p.withdrawn = true
            p.batch?.let { b -> if (b.abandoned()) b.job?.cancel() }
        }
    }

    /** One image per call for the on-device model: its cost is tokens in a 1280-token cache, not round trips. */
    private fun imagesPerCall(engineId: EngineId) = if (engineId.isLocalLlm) 1 else IMAGES_PER_CALL

    private suspend fun runBatch(engineId: EngineId, batch: List<Pending>) {
        val items = batch.mapIndexed { idx, p -> p.item.copy(i = idx) }
        val src = batch.first().src; val tgt = batch.first().tgt
        val allGlossary = HashMap<String, String>().apply { batch.forEach { putAll(it.glossary) } }
        val sources = batch.map { it.item.text }
        // Matched terms only, unless a crop's text is unknown until the engine reads it.
        val glossary = TranslationQuality.matchedGlossary(allGlossary, sources, includeAll = batch.any { it.read })
        val allCorrections = HashMap<String, String>().apply { batch.forEach { putAll(it.corrections) } }
        val corrections = TranslationQuality.matchedCorrections(allCorrections, sources)
            .let { if (engineId.isLocalLlm) it.take(2) else it }
        // A small on-device model copies names out of caption context into later labels (Henry
        // Hayes came back as Phil Coulson). Dialogue continuity is useful; caption/name context
        // is contamination, and eight blocks crowd Gemma's 4096-token cache.
        val context = batch.flatMap { it.context }.distinct()
            .let { pairs ->
                if (engineId.isLocalLlm) pairs.filter { it.role == com.smnexstudio.panelglass.core.model.TextRole.DIALOGUE }.takeLast(4)
                else pairs.takeLast(TranslationQuality.CONTEXT_BLOCKS)
            }
        val engine = when (val r = registry.resolve(engineId)) {
            is EngineResolution.Ready -> r.engine
            is EngineResolution.Failed -> { batch.forEach { it.result.completeExceptionally(EngineException(r.failure)) }; return }
        }
        var montage: ByteArray? = null; var montageIdx: List<Int> = emptyList()
        var readImages: Map<Int, ByteArray> = emptyMap()
        if (engine.acceptsImages) {
            readImages = batch.withIndex().filter { it.value.read }.associate { it.index to CropJpeg.encode(it.value.crop!!) }
            val crops = batch.withIndex().filter { !it.value.read && it.value.item.kind == RegionKind.SFX && it.value.crop != null }
            if (crops.isNotEmpty()) {
                montage = SfxMontage.build(crops.map { it.value.crop!! })
                montageIdx = crops.map { it.index }
            }
        }
        val req = TranslateRequest(
            items, src, tgt, glossary, context, montage, montageIdx, readImages, batch.first().notes,
            corrections = corrections, contextSummary = TranslationQuality.contextSummary(context),
        )

        var attempt = 0
        while (true) {
            try {
                var result = engine.translate(req).associateBy { it.i }
                fun cleaned(idx: Int, raw: String?): String {
                    val text = TranslationQuality.stripInternalMarkers(raw?.trim().orEmpty())
                    if (text.isBlank()) return ""
                    val source = batch[idx].item.text.ifBlank { result[idx]?.source.orEmpty() }
                    val enforced = if (tgt == Lang.AR) {
                        NameMemory.arabicPunctuation(NameMemory.enforce(source, text, allGlossary))
                    } else text
                    // A word said twice in one line is collapsed here, deterministically, instead of
                    // spending a retry on it; a source that repeats itself keeps its emphasis.
                    return TranslationQuality.collapseRepeatedWords(source, enforced)
                }
                fun gate(): Map<Int, List<TranslationQuality.Issue>> = TranslationQuality.inspect(
                    items = items,
                    outputs = items.associate { it.i to cleaned(it.i, result[it.i]?.text) },
                    sources = items.associate { it.i to it.text.ifBlank { result[it.i]?.source.orEmpty() } },
                    src = src, tgt = tgt, glossary = glossary, knownGlossary = allGlossary,
                    geometry = batch.withIndex().mapNotNull { (idx, p) ->
                        val box = p.bbox ?: return@mapNotNull null
                        if (p.pageWidth <= 0 || p.pageHeight <= 0) null else idx to (box to (p.pageWidth to p.pageHeight))
                    }.toMap(),
                )
                var issues = gate()
                // Re-ask only the flagged blocks, once, with the reason; the rest of the page is not re-billed.
                val retry = issues.filterValues { list -> list.any { it.retryable } }.keys
                if (retry.isNotEmpty()) {
                    val retryItems = items.filter { it.i in retry }
                    val retryReq = req.withItems(retryItems).let {
                        TranslateRequest(
                            it.items, it.src, it.tgt, it.glossary, it.priorContext, null, emptyList(), it.readImages, it.notes,
                            it.corrections, it.contextSummary,
                            qualityFeedback = retry.associateWith { idx -> issues.getValue(idx).joinToString(", ") { issue -> issue.name } },
                        )
                    }
                    val second = runCatching {
                        if (engineId.isLocalLlm) {
                            // Gemma retry: one flagged block at a time, with no page context to copy
                            // names from. Re-sending the same group/context reproduced the fault.
                            retryItems.flatMap { item ->
                                val single = TranslateRequest(
                                    listOf(item), retryReq.src, retryReq.tgt, retryReq.glossary,
                                    emptyList(), null, emptyList(), retryReq.readImages, retryReq.notes,
                                    retryReq.corrections, "",
                                    qualityFeedback = mapOf(item.i to retryReq.qualityFeedback.getValue(item.i)),
                                )
                                engine.translate(single)
                            }.associateBy { it.i }
                        } else {
                            engine.translate(retryReq).associateBy { it.i }
                        }
                    }.getOrNull()
                    if (second != null) {
                        val merged = result.toMutableMap()
                        second.forEach { (idx, item) -> if (item.text.isNotBlank()) merged[idx] = item }
                        val before = issues.values.sumOf { it.size }
                        val saved = result
                        result = merged
                        val after = gate()
                        // Keep whichever answer the gate faults less; a worse retry never replaces a better first try.
                        if (after.values.sumOf { it.size } <= before) issues = after else { result = saved }
                    }
                }
                batch.forEachIndexed { idx, p ->
                    val got = result[idx]
                    // No silent fallback to the source: a blank/flagged answer is held for review, not lettered.
                    val text = cleaned(idx, got?.text)
                    val reasons = issues[idx].orEmpty().map { it.name }
                    p.result.complete(Reading(text, got?.source, reasons))
                }
                return
            } catch (e: CancellationException) {
                batch.forEach { it.result.cancel(e) }
                throw e
            } catch (e: EngineException) {
                val wait = EngineRetry.delayFor(e.failure, ++attempt)
                if (wait != null) { delay(wait); continue }
                batch.forEach { it.result.completeExceptionally(e) }
                return
            } catch (e: Exception) {
                batch.forEach { it.result.completeExceptionally(EngineException(EngineFailure.Unavailable(engineId), e)) }
                return
            }
        }
    }

    companion object {
        const val MAX_ITEMS = 60
        const val IMAGES_PER_CALL = 3
        const val WINDOW_MS = 80L
    }
}

/** One region crop as a JPEG for an engine to read: legible lettering at the fewest image tokens. */
object CropJpeg {
    /**
     * Pixel budget, not just a longest-side cap. The old 512 px side turned a wide Studio caption such as
     * 1600x300 into 512x96, where the lettering could become unreadable. Keeping the same 512x512 pixel budget
     * while allowing a 1024 px long side sends that caption at 1024x192: no more pixels overall, but twice the
     * letter height. A square crop is still bounded to about 512x512.
     */
    private const val MAX_SIDE = 1024
    private const val MAX_PIXELS = 512 * 512

    /** The size [encode] will send for a [width]x[height] crop; never upscales. */
    fun targetSize(width: Int, height: Int): Pair<Int, Int> {
        val w = width.coerceAtLeast(1)
        val h = height.coerceAtLeast(1)
        val bySide = MAX_SIDE.toDouble() / maxOf(w, h)
        val byPixels = sqrt(MAX_PIXELS.toDouble() / (w.toDouble() * h.toDouble()))
        val scale = minOf(1.0, bySide, byPixels)
        return (w * scale).toInt().coerceAtLeast(1) to (h * scale).toInt().coerceAtLeast(1)
    }

    fun encode(crop: Bitmap): ByteArray {
        val (targetWidth, targetHeight) = targetSize(crop.width, crop.height)
        val scaled = if (targetWidth == crop.width && targetHeight == crop.height) crop else {
            Bitmap.createScaledBitmap(crop, targetWidth, targetHeight, true)
        }
        val out = ByteArrayOutputStream()
        scaled.compress(Bitmap.CompressFormat.JPEG, 85, out)
        if (scaled !== crop) scaled.recycle()
        return out.toByteArray()
    }
}

/** Lays SFX crops into a numbered grid so a vision model can read them in the same call as the dialogue. */
object SfxMontage {
    private const val CELL = 160
    private const val PAD = 6

    fun build(crops: List<Bitmap>): ByteArray {
        val cols = ceil(sqrt(crops.size.toDouble())).toInt().coerceAtLeast(1)
        val rows = ceil(crops.size / cols.toFloat()).toInt().coerceAtLeast(1)
        val bmp = Bitmap.createBitmap(cols * CELL, rows * CELL, Bitmap.Config.RGB_565)
        val canvas = Canvas(bmp)
        canvas.drawColor(Color.WHITE)
        val border = Paint().apply { color = Color.LTGRAY; style = Paint.Style.STROKE; strokeWidth = 2f }
        val label = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = Color.RED; textSize = 18f; isFakeBoldText = true }
        val img = Paint(Paint.FILTER_BITMAP_FLAG)
        for ((k, crop) in crops.withIndex()) {
            val cx = (k % cols) * CELL; val cy = (k / cols) * CELL
            val inner = CELL - 2 * PAD - 18
            val scale = minOf(inner.toFloat() / crop.width, inner.toFloat() / crop.height, 1f)
            val w = (crop.width * scale).toInt().coerceAtLeast(1); val h = (crop.height * scale).toInt().coerceAtLeast(1)
            val left = cx + (CELL - w) / 2; val top = cy + 18 + (inner - h) / 2
            canvas.drawBitmap(crop, null, Rect(left, top, left + w, top + h), img)
            canvas.drawRect(cx + 1f, cy + 1f, cx + CELL - 1f, cy + CELL - 1f, border)
            canvas.drawText((k + 1).toString(), cx + 4f, cy + 16f, label)
        }
        val out = ByteArrayOutputStream()
        bmp.compress(Bitmap.CompressFormat.JPEG, 82, out)
        bmp.recycle()
        return out.toByteArray()
    }
}
