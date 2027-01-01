package com.smnexstudio.panelglass.core.ocr

import ai.onnxruntime.OnnxTensor
import ai.onnxruntime.OrtEnvironment
import ai.onnxruntime.OrtSession
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Paint
import android.graphics.Rect
import com.smnexstudio.panelglass.core.model.IntRect
import com.smnexstudio.panelglass.core.model.Lang
import com.smnexstudio.panelglass.core.model.TextLine
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import java.nio.ByteBuffer
import java.nio.ByteOrder
import javax.inject.Inject
import javax.inject.Singleton
import kotlin.math.ceil
import kotlin.math.exp
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt

/** Pure planning/decoding for the experimental English PP-OCR recogniser, kept JVM-testable. */
object EnglishPpOcr {
    const val INPUT_HEIGHT = 48
    const val MIN_INPUT_WIDTH = 32
    const val MAX_INPUT_WIDTH = 1600

    /**
     * Width at the model's fixed height, preserving the line's aspect. A long caption is never squeezed to
     * the old fixed 320 px: the isolated trial showed that broke `BOBBI MORSE (A.K.A. MOCKINGBIRD)`.
     */
    fun inputWidth(width: Int, height: Int): Int {
        require(width > 0 && height > 0)
        return ceil(INPUT_HEIGHT * width.toDouble() / height).toInt().coerceIn(MIN_INPUT_WIDTH, MAX_INPUT_WIDTH)
    }

    /** Horizontal source segments for an exceptionally long line, with overlap so no word is cut in two. */
    fun segments(width: Int, height: Int): List<IntRange> {
        require(width > 0 && height > 0)
        val maxSegment = max(64, height * 25)
        if (width <= maxSegment) return listOf(0 until width)
        val overlap = max(16, height * 3)
        val step = maxSegment - overlap
        val out = ArrayList<IntRange>()
        var start = 0
        while (start < width) {
            val end = min(width, start + maxSegment)
            out += start until end
            if (end == width) break
            start += step
        }
        return out
    }

    /** Joins overlapping segment readings, removing the longest repeated word/character overlap. */
    fun joinSegments(parts: List<String>): String {
        var joined = ""
        for (raw in parts) {
            val part = raw.trim().replace(Regex("\\s+"), " ")
            if (part.isEmpty()) continue
            if (joined.isEmpty()) {
                joined = part
                continue
            }
            val leftWords = joined.split(' ')
            val rightWords = part.split(' ')
            // The same overlap word read with different case/punctuation by each segment
            // ("CONNECTICUT," / "connecticut") is still one word, not two in the joined line.
            fun key(word: String) = word.lowercase().trim { !it.isLetterOrDigit() }
            var overlapWords = 0
            for (n in min(leftWords.size, rightWords.size) downTo 1) {
                if (leftWords.takeLast(n).map(::key) == rightWords.take(n).map(::key)) {
                    overlapWords = n
                    break
                }
            }
            joined = if (overlapWords > 0) {
                (leftWords + rightWords.drop(overlapWords)).joinToString(" ")
            } else {
                "$joined $part"
            }
        }
        return joined.trim()
    }

    /** Parses only `PostProcess.character_dict` from the model's own inference.yml. */
    fun parseDictionary(yaml: String): List<String> {
        val out = ArrayList<String>()
        var inDictionary = false
        for (line in yaml.lineSequence()) {
            if (line.trim() == "character_dict:") {
                inDictionary = true
                continue
            }
            if (!inDictionary) continue
            val trimmed = line.trimStart()
            if (!trimmed.startsWith("- ")) {
                if (trimmed.isNotEmpty()) break
                continue
            }
            var value = trimmed.removePrefix("- ").trim()
            if (value.length >= 2 && value.first() == '\'' && value.last() == '\'') {
                value = value.substring(1, value.lastIndex).replace("''", "'")
            } else if (value.length >= 2 && value.first() == '"' && value.last() == '"') {
                value = value.substring(1, value.lastIndex)
            }
            out += value
        }
        return out
    }

    class Decoded(val text: String, val score: Float)

    /** Greedy CTC decode. Label 0 is blank; dictionary labels follow, then the appended space label. */
    fun decode(scores: FloatArray, steps: Int, classes: Int, dictionary: List<String>): Decoded {
        require(steps >= 0 && classes > 0 && scores.size >= steps * classes)
        val labels = listOf("") + dictionary + listOf(" ")
        val text = StringBuilder()
        var previous = -1
        var scoreSum = 0.0
        var scoreCount = 0
        for (step in 0 until steps) {
            val offset = step * classes
            var best = 0
            var bestValue = scores[offset]
            var maxValue = scores[offset]
            for (i in 1 until classes) {
                val value = scores[offset + i]
                if (value > bestValue) {
                    bestValue = value
                    best = i
                }
                if (value > maxValue) maxValue = value
            }
            if (best != previous && best != 0 && best < labels.size) {
                text.append(labels[best])
                val probability = if (bestValue in 0f..1f && maxValue <= 1f) {
                    bestValue.toDouble()
                } else {
                    var denominator = 0.0
                    for (i in 0 until classes) denominator += exp((scores[offset + i] - maxValue).toDouble())
                    exp((bestValue - maxValue).toDouble()) / denominator
                }
                scoreSum += probability
                scoreCount++
            }
            previous = best
        }
        return Decoded(
            text.toString().trim().replace(Regex("\\s+"), " "),
            if (scoreCount == 0) 0f else (scoreSum / scoreCount).toFloat(),
        )
    }

    /**
     * A vision engine reads dialogue crops itself, but downloaded English caption OCR must still
     * read free text: otherwise captions/titles bypass OCR entirely and the model is never used.
     */
    fun readsFreeTextForVisionEngine(lang: Lang, available: Boolean, kind: BoxKind): Boolean =
        lang == Lang.EN && available && kind == BoxKind.TEXT_FREE

    /** Whether the PP-OCR reading may replace ML Kit for one crop. Scores are not cross-engine probabilities. */
    fun preferPpOcr(mlKit: List<TextLine>, ppOcr: List<TextLine>, freeText: Boolean): Boolean {
        fun letters(lines: List<TextLine>) = lines.sumOf { it.text.count(Char::isLetter) }
        val ppLetters = letters(ppOcr)
        if (ppLetters < 2) return false
        val ppScore = ppOcr.filter { it.text.any(Char::isLetter) }
            .sumOf { it.confidence.toDouble() * it.text.count(Char::isLetter) } / ppLetters
        if (ppScore < MIN_SCORE) return false
        val mlLetters = letters(mlKit)
        if (freeText) {
            // A longer, confident ML Kit reading is probably a line PP-OCR collapsed or missed.
            // The old 60% rule could replace a full A.K.A. caption with only its alias; a second
            // recogniser may correct spelling, not silently drop 15%+ of the lettering.
            return mlLetters == 0 || OcrReadingChoice.needsContrast(mlKit) || ppLetters * 20 >= mlLetters * 17
        }
        return mlLetters == 0 || OcrReadingChoice.needsContrast(mlKit) && ppLetters >= mlLetters
    }

    const val MIN_SCORE = 0.60f
}

/**
 * Experimental second recogniser for English captions/titles and weak ML Kit crops. The model reads one
 * line at a time, so a container crop is split by ink-row projection first; each line keeps its natural
 * aspect at height 48, and exceptionally long lines are read in overlapping segments.
 */
@Singleton
class EnglishPpOcrRecognizer @Inject constructor(private val store: EnglishOcrStore) : CropRecognizer {
    private val mutex = Mutex()
    private var env: OrtEnvironment? = null
    private var session: OrtSession? = null
    private var dictionary: List<String> = emptyList()
    private var loadedFor: String? = null

    val isAvailable: Boolean get() = store.isReady

    suspend fun warmUp() {
        if (isAvailable) mutex.withLock { ensureSession() }
    }

    override suspend fun recognize(crop: Bitmap, lang: Lang): List<TextLine> {
        if (lang != Lang.EN || !isAvailable || crop.width < 4 || crop.height < 4) return emptyList()
        return mutex.withLock {
            val s = ensureSession() ?: return@withLock emptyList()
            val e = env ?: return@withLock emptyList()
            runCatching {
                lineBoxes(crop).mapNotNull { box ->
                    val line = Bitmap.createBitmap(crop, box.left, box.top, box.width, box.height)
                    try {
                        val decoded = readLine(line, s, e)
                        if (decoded.text.none(Char::isLetter)) null
                        else TextLine(box, decoded.text, confidence = decoded.score)
                    } finally {
                        line.recycle()
                    }
                }
            }.getOrElse {
                android.util.Log.w(TAG, "English PP-OCR failed: ${it::class.simpleName}")
                emptyList()
            }
        }
    }

    private fun ensureSession(): OrtSession? {
        if (!store.isReady) return null
        val files = store.files
        val identity = "${files.model.absolutePath}:${files.model.length()}:${files.dictionary.length()}"
        if (session != null && loadedFor == identity) return session
        return runCatching {
            session?.close()
            val parsed = EnglishPpOcr.parseDictionary(files.dictionary.readText(Charsets.UTF_8))
            require(parsed.size == DICTIONARY_SIZE) { "Unexpected English OCR dictionary" }
            dictionary = parsed
            val e = OrtEnvironment.getEnvironment().also { env = it }
            e.createSession(files.model.absolutePath, OrtCpu.options(xnnpack = false)).also {
                session = it
                loadedFor = identity
            }
        }.onFailure {
            android.util.Log.w(TAG, "English PP-OCR unavailable: ${it::class.simpleName}")
            session = null
            loadedFor = null
        }.getOrNull()
    }

    /** Ink-row bands in the crop; one whole-crop band when projection cannot separate anything safely. */
    private fun lineBoxes(crop: Bitmap): List<IntRect> {
        val pixels = IntArray(crop.width * crop.height)
        crop.getPixels(pixels, 0, crop.width, 0, 0, crop.width, crop.height)
        val binary = HighContrast.binarize(pixels, crop.width, crop.height)
            ?: return listOf(IntRect(0, 0, crop.width, crop.height))
        val inkRows = BooleanArray(crop.height)
        val minInk = max(1, (crop.width * 0.002f).roundToInt())
        for (y in 0 until crop.height) {
            var ink = 0
            val offset = y * crop.width
            for (x in 0 until crop.width) if (binary[offset + x] == BLACK) ink++
            inkRows[y] = ink >= minInk
        }
        val bands = ArrayList<IntRange>()
        var start = -1
        var lastInk = -1
        val maxGap = max(2, (crop.height * 0.08f).roundToInt())
        for (y in inkRows.indices) {
            if (!inkRows[y]) continue
            if (start < 0) start = y
            else if (y - lastInk > maxGap + 1) {
                bands += start..lastInk
                start = y
            }
            lastInk = y
        }
        if (start >= 0) bands += start..lastInk
        val usable = bands.filter { it.last - it.first + 1 >= max(4, crop.height / 20) }
        if (usable.isEmpty()) return listOf(IntRect(0, 0, crop.width, crop.height))
        return usable.map { band ->
            val pad = max(2, ((band.last - band.first + 1) * 0.18f).roundToInt())
            IntRect(0, max(0, band.first - pad), crop.width, min(crop.height, band.last + 1 + pad))
        }
    }

    private fun readLine(line: Bitmap, session: OrtSession, env: OrtEnvironment): EnglishPpOcr.Decoded {
        val parts = EnglishPpOcr.segments(line.width, line.height).map { range ->
            val segment = if (range.first == 0 && range.last == line.width - 1) line else {
                Bitmap.createBitmap(line, range.first, 0, range.last - range.first + 1, line.height)
            }
            try {
                readSegment(segment, session, env)
            } finally {
                if (segment !== line) segment.recycle()
            }
        }
        val text = EnglishPpOcr.joinSegments(parts.map { it.text })
        val scored = parts.filter { it.text.any(Char::isLetter) }
        val score = if (scored.isEmpty()) 0f else {
            scored.sumOf { it.score.toDouble() * it.text.count(Char::isLetter) } /
                scored.sumOf { it.text.count(Char::isLetter) }
        }.toFloat()
        return EnglishPpOcr.Decoded(text, score)
    }

    private fun readSegment(segment: Bitmap, session: OrtSession, env: OrtEnvironment): EnglishPpOcr.Decoded {
        val width = EnglishPpOcr.inputWidth(segment.width, segment.height)
        val resized = Bitmap.createBitmap(width, EnglishPpOcr.INPUT_HEIGHT, Bitmap.Config.ARGB_8888).also { out ->
            Canvas(out).drawBitmap(
                segment, null, Rect(0, 0, width, EnglishPpOcr.INPUT_HEIGHT),
                Paint(Paint.FILTER_BITMAP_FLAG),
            )
        }
        try {
            val pixels = IntArray(width * EnglishPpOcr.INPUT_HEIGHT)
            resized.getPixels(pixels, 0, width, 0, 0, width, EnglishPpOcr.INPUT_HEIGHT)
            val plane = pixels.size
            val input = ByteBuffer.allocateDirect(3 * plane * 4).order(ByteOrder.nativeOrder()).asFloatBuffer()
            for (i in pixels.indices) {
                val c = pixels[i]
                // PaddleOCR reads BGR and normalises each channel to [-1, 1].
                input.put(i, (((c and 0xFF) / 255f) - 0.5f) / 0.5f)
                input.put(plane + i, ((((c shr 8) and 0xFF) / 255f) - 0.5f) / 0.5f)
                input.put(2 * plane + i, ((((c shr 16) and 0xFF) / 255f) - 0.5f) / 0.5f)
            }
            val tensor = OnnxTensor.createTensor(
                env, input, longArrayOf(1, 3, EnglishPpOcr.INPUT_HEIGHT.toLong(), width.toLong()),
            )
            try {
                session.run(mapOf(session.inputNames.first() to tensor)).use { result ->
                    val output = result.get(0) as OnnxTensor
                    val shape = output.info.shape
                    require(shape.size == 3 && shape[0] == 1L) { "Unexpected English OCR output" }
                    val steps = shape[1].toInt()
                    val classes = shape[2].toInt()
                    val buffer = output.floatBuffer
                    val scores = FloatArray(buffer.remaining()).also { buffer.get(it) }
                    return EnglishPpOcr.decode(scores, steps, classes, dictionary)
                }
            } finally {
                tensor.close()
            }
        } finally {
            resized.recycle()
        }
    }

    fun close() {
        runCatching { session?.close() }
        session = null
        loadedFor = null
    }

    companion object {
        private const val TAG = "EnglishPpOcr"
        private const val BLACK = 0xFF000000.toInt()
        const val DICTIONARY_SIZE = 440
    }
}
