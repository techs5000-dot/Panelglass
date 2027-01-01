package com.smnexstudio.panelglass.core.model

import kotlinx.serialization.Serializable
import java.security.MessageDigest

@Serializable
data class ContextPair(val source: String, val translation: String, val role: TextRole = TextRole.DIALOGUE)

/** What a block is doing on the page, finer than its detector shape: a caption label is not dialogue. */
@Serializable
enum class TextRole { DIALOGUE, CAPTION, TITLE, SIGN, SFX }

/** One block the quality gate could not clear, for a review list instead of silent wrong lettering. */
@Serializable
data class ReviewItem(
    val index: Int,
    val reasons: List<String>,
    val source: String = "",
    val candidate: String = "",
)

@Serializable
data class TranslateConfig(
    val src: Lang,
    val tgt: Lang,
    val engineId: EngineId,
    /** The selected model within [engineId], when the engine has one; part of translation-cache identity. */
    val engineModel: String = "",
    /** The Custom AI server address, when applicable; the same model name on another server is another variant. */
    val engineEndpoint: String = "",
    val sfxMode: SfxMode = SfxMode.REPLACE,
    val freeTextMode: FreeTextMode = FreeTextMode.OVERLAY,
    /** The lettering font, a Studio font id; null is the target language's default ([Settings.readerFontId]). */
    val fontId: String? = null,
    /** 0..100; 100 means lossless WEBP patches. */
    val patchQuality: Int = 100,
    val seriesKey: String = "",
    val glossary: Map<String, String> = emptyMap(),
    /** The reader's own corrected source→translation pairs for this series; exact matches never reach an engine. */
    val corrections: Map<String, String> = emptyMap(),
    val contextMode: ContextMode = ContextMode.BATCHED,
    /** The user's notes for the AI engines: Settings' notes until the pipeline adds the series' ([TranslationNotes]). */
    val notes: String = "",
    /** How long one Custom AI call may run ([Settings.customTimeoutSec]); other engines keep the pipeline's own cap. */
    val customTimeoutMs: Long = Settings.DEFAULT_CUSTOM_TIMEOUT_SEC * 1000L,
)

/**
 * Cache identity for everything in a [TranslateConfig] that can change the translated or rendered result.
 *
 * The patch cache historically keyed only image + languages + engine + pipeline version + font + a glossary/notes
 * digest. That reused a page after the reader changed the model inside the same engine, the SFX mode, or the
 * free-text mode. [patchVariant] is the value the pipeline should append to its patch-cache key; [sfxVariant] is
 * the narrower identity used by the SFX cache. Notes are digested after [TranslationNotes.forPair], so the untouched
 * English/honorific default does not create a different identity from its Arabic-pair equivalent.
 */
object TranslationCacheIdentity {
    fun patchVariant(cfg: TranslateConfig): String = digest(
        listOf(
            cfg.src.code,
            cfg.tgt.code,
            cfg.engineId.name,
            cfg.engineModel,
            cfg.engineEndpoint,
            cfg.sfxMode.name,
            cfg.freeTextMode.name,
            cfg.contextMode.name,
            cfg.fontId.orEmpty(),
            cfg.patchQuality.toString(),
            instructions(cfg),
        ),
    )

    fun sfxVariant(cfg: TranslateConfig): String = digest(
        listOf(cfg.src.code, cfg.tgt.code, cfg.engineId.name, cfg.engineModel, cfg.engineEndpoint, instructions(cfg)),
    )

    private fun instructions(cfg: TranslateConfig): String =
        cfg.glossary.entries.sortedBy { it.key }.joinToString("\n") { it.key + "\u0000" + it.value } +
            "\u0001" + TranslationNotes.forPair(cfg.notes, cfg.src, cfg.tgt)

    private fun digest(parts: List<String>): String =
        MessageDigest.getInstance("SHA-256")
            .digest(parts.joinToString("\u0002").toByteArray())
            .take(12)
            .joinToString("") { "%02x".format(it) }
}

/** Where the pipeline gets its pixels: a platform bitmap (the reader's viewport snapshot) the pipeline module unwraps. */
sealed class ImageSource {
    class Native(val handle: Any) : ImageSource()
}

/**
 * A rendered region as a percentage-positioned WEBP overlay. Never a whole image.
 *
 * A freshly rendered patch also carries its [image] (a platform bitmap the reader shows as it is) and is encoded only
 * when [webp] is first read (the patch cache, the debug dump), off the path to the screen: encoding lossless WEBP and
 * decoding it straight back cost every patch twice before it could be shown. One read from the cache has bytes only.
 */
class Patch private constructor(
    val xPct: Float,
    val yPct: Float,
    val wPct: Float,
    val hPct: Float,
    /** The rendered pixels, never recycled (the reader may still draw them); null for a patch read from the cache. */
    val image: Any?,
    encoded: Lazy<ByteArray>,
) {
    /** From WEBP bytes (the patch cache). */
    constructor(xPct: Float, yPct: Float, wPct: Float, hPct: Float, webp: ByteArray) :
        this(xPct, yPct, wPct, hPct, null, lazyOf(webp))

    /** From rendered pixels; [encode] runs once, when [webp] is first read. */
    constructor(xPct: Float, yPct: Float, wPct: Float, hPct: Float, image: Any, encode: () -> ByteArray) :
        this(xPct, yPct, wPct, hPct, image, lazy(encode))

    val webp: ByteArray by encoded
}

data class PageResult(
    val imageId: String,
    val width: Int,
    val height: Int,
    val regionCount: Int,
    val patchCount: Int,
    val fromCache: Boolean,
    val skippedReason: SkipReason? = null,
    val timingMs: Long = 0,
    val contextPairs: List<ContextPair> = emptyList(),
    /** Blocks held back by the quality gate (not rendered), in reading order. */
    val reviewItems: List<ReviewItem> = emptyList(),
    /** Text blocks left untranslated because the bitmap's edge cut them (viewport snapshots); in bitmap pixels. */
    val deferred: List<IntRect> = emptyList(),
)

enum class SkipReason { NO_REGIONS, TOO_SMALL }

@Serializable
data class RegionItem(
    val i: Int,
    val imageId: String,
    val kind: RegionKind,
    val text: String,
    /** Reading order within its page (0-based), independent of the batch-local [i]. */
    val order: Int = i,
    val role: TextRole = TextRole.DIALOGUE,
    /** Soft lettering budget in characters; 0 means the engine judges from the source. */
    val maxChars: Int = 0,
)

/** [source] is what the engine read, for items it was asked to read from an image ([TranslateRequest.readImages]). */
@Serializable
data class TranslatedItem(val i: Int, val text: String, val source: String? = null)

class TranslateRequest(
    val items: List<RegionItem>,
    val src: Lang,
    val tgt: Lang,
    val glossary: Map<String, String> = emptyMap(),
    val priorContext: List<ContextPair> = emptyList(),
    /** Indexed grid of SFX crops (JPEG bytes) for vision-capable engines; unused until the OCR step returns. */
    val sfxMontage: ByteArray? = null,
    /** Item indices (`i`) that appear in the montage, in cell order. */
    val sfxMontageIndices: List<Int> = emptyList(),
    /**
     * Items the engine reads itself, by `i`: JPEG crop of the region. Their `text` is empty; the reply carries the text
     * read ([TranslatedItem.source]) and its translation. Only for engines with [EngineId.readsCrops].
     */
    val readImages: Map<Int, ByteArray> = emptyMap(),
    /**
     * The user's own instructions (characters' pronouns, series notes, Settings' notes; [TranslationNotes]). Unlike
     * page text they are followed. Machine translation (ML Kit) has no prompt and ignores them.
     */
    val notes: String = "",
    /** Matched human corrections for this page only, as worked examples (exact matches are answered locally). */
    val corrections: List<ContextPair> = emptyList(),
    /** Compact summary of the preceding pages' end; continuity only, never re-translated. */
    val contextSummary: String = "",
    /** Why item `i` is being asked again after the quality gate flagged its first answer. */
    val qualityFeedback: Map<Int, String> = emptyMap(),
) {
    /** Subset request for retries/fallbacks. The montage is dropped: its cell numbering would no longer match. */
    fun withItems(subset: List<RegionItem>): TranslateRequest {
        val ids = subset.map { it.i }.toSet()
        return TranslateRequest(
            subset, src, tgt, glossary, priorContext, null, emptyList(), readImages.filterKeys { it in ids }, notes,
            corrections, contextSummary, qualityFeedback.filterKeys { it in ids },
        )
    }
}
