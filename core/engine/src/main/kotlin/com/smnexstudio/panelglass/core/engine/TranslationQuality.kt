package com.smnexstudio.panelglass.core.engine

import com.smnexstudio.panelglass.core.model.ContextPair
import com.smnexstudio.panelglass.core.model.IntRect
import com.smnexstudio.panelglass.core.model.Lang
import com.smnexstudio.panelglass.core.model.RegionItem
import com.smnexstudio.panelglass.core.model.RegionKind
import com.smnexstudio.panelglass.core.model.TextRegion
import com.smnexstudio.panelglass.core.model.TextRole

/**
 * The page contract's deterministic half: classify each block, send only the glossary/corrections/context
 * that match this page, and gate every answer before it is lettered. No model is asked to judge itself;
 * a flagged block is re-asked once with the reason, and what still fails is marked for review instead of
 * being drawn silently wrong (an empty caption strip, English left under Arabic, a name re-decided).
 */
object TranslationQuality {
    /** Preceding blocks carried as continuity: the end of the previous page, not the whole chapter. */
    const val CONTEXT_BLOCKS = 8
    private const val CONTEXT_CHARS = 1_200
    private const val CORRECTION_EXAMPLES = 6

    enum class Issue(val retryable: Boolean) {
        EMPTY(true),
        ECHO(true),
        LATIN_REMAINS(true),
        NAME_MISMATCH(true),
        DUPLICATE(true),
        REPEATED_WORD(true),
        TOO_LONG(true),
        OUT_OF_BOUNDS(false),
        TOO_SMALL(false),
    }

    /** The block's job on the page. A short caption label is a title/place, never dialogue. */
    fun roleOf(kind: RegionKind, text: String): TextRole = when (kind) {
        RegionKind.SFX -> TextRole.SFX
        RegionKind.ENCLOSED -> TextRole.DIALOGUE
        RegionKind.CAPTION -> if (isLabel(text)) TextRole.TITLE else TextRole.CAPTION
        RegionKind.FREE, RegionKind.IN_SCENE -> if (isLabel(text)) TextRole.SIGN else TextRole.CAPTION
    }

    fun roleOf(region: TextRegion): TextRole = roleOf(region.kind, region.text)

    /**
     * Internal role/kind markers are instructions to the engine, never lettering. Models echo them
     * back ("(SIGN) وكالة شيلد" on Ahmed's page, the marker first in logical order and last on the
     * RTL page), so they are stripped deterministically wherever they land in an answer.
     */
    fun stripInternalMarkers(output: String): String =
        output.replace(Regex("""(?i)[\[(]\s*(?:DIALOGUE|CAPTION|TITLE|SIGN|SFX|ENCLOSED|FREE|IN_SCENE)\s*[\])]\s*"""), "")
            .replace(Regex("\\s+([،؟؛.!…:])"), "$1").trim()

    /** A leaked internal marker, or a remembered name lettered more times than the source mentions it. */
    fun hasMarkerOrDuplicatedName(source: String, output: String, glossary: Map<String, String>): Boolean {
        if (stripInternalMarkers(output) != output.trim()) return true
        for ((term, rendering) in glossary) {
            if (term.isBlank() || rendering.isBlank() || !mentions(source, term)) continue
            val allowed = maxOf(1, mentionCount(source, term))
            if (renderingOccurrences(output, rendering) > allowed) return true
            val words = rendering.trim().split(Regex("\\s+"))
            if (words.size > 1) {
                val surname = words.last()
                val repeatedSurname = Regex(
                    Regex.escape(rendering.trim()) + """\s*[,،]?\s+""" + Regex.escape(surname) + """(?![ء-يٮ-ۓ])"""
                )
                if (repeatedSurname.containsMatchIn(output)) return true
            }
        }
        return false
    }

    fun mentionCount(text: String, term: String): Int {
        val t = term.trim()
        if (t.isEmpty() || text.isEmpty()) return 0
        val letters = t.filter { it.isLetter() }
        val pattern = if (Regex("""(?:[A-Za-z]\.){2,}[A-Za-z]?\.?""").matches(t)) {
            letters.map { Regex.escape(it.toString()) }.joinToString("""\.?""") + """\.?"""
        } else Regex.escape(t)
        return Regex("""(?<![A-Za-z])$pattern(?![A-Za-z])""", RegexOption.IGNORE_CASE).findAll(text).count()
    }

    fun renderingOccurrences(output: String, rendering: String): Int {
        val r = rendering.trim()
        if (r.isEmpty()) return 0
        val letter = """[ء-يٮ-ۓ]"""
        return Regex("""(?<!$letter)""" + Regex.escape(r) + """(?!$letter)""").findAll(output).count()
    }

    /** A label: a few words, no sentence punctuation — "STAMFORD, CONNECTICUT.", "BATTLECARRIER PERICLES." */
    private fun isLabel(text: String): Boolean {
        val t = text.trim()
        if (t.isEmpty()) return false
        if (t.any { it in "?!;:" } || "..." in t) return false
        val letters = t.filter { it.isLetter() }
        val shouted = letters.isNotEmpty() && letters.count { it.isUpperCase() } >= letters.length * 3 / 4
        return shouted && t.split(Regex("\\s+")).size <= 6
    }

    /** Soft lettering budget: Arabic runs longer than English, a title must stay a title. */
    fun maxChars(role: TextRole, source: String): Int = when (role) {
        TextRole.SFX -> 16
        TextRole.TITLE, TextRole.SIGN -> maxOf(24, source.trim().length * 2)
        TextRole.CAPTION, TextRole.DIALOGUE -> maxOf(60, source.trim().length * 2)
    }

    /**
     * Only the glossary terms this page actually mentions (plus every term when a crop is being read and
     * its text is not known yet). A series glossary grows all chapter; sending it whole wastes tokens and
     * can pull an unrelated name into a bubble.
     */
    fun matchedGlossary(
        glossary: Map<String, String>,
        sources: List<String>,
        includeAll: Boolean = false,
    ): Map<String, String> {
        if (glossary.isEmpty() || includeAll) return glossary
        val haystack = sources.joinToString("\n")
        return glossary.filter { (term, _) -> term.isNotBlank() && mentions(haystack, term) }
    }

    /** Human corrections worth showing as examples for [sources]: sharing a name/term, capped. */
    fun matchedCorrections(
        corrections: Map<String, String>,
        sources: List<String>,
    ): List<ContextPair> {
        if (corrections.isEmpty()) return emptyList()
        val sourceTokens = sources.flatMap { significantTokens(it) }.toSet()
        return corrections.entries
            .filter { (source, _) -> significantTokens(source).any { it in sourceTokens } }
            .take(CORRECTION_EXAMPLES)
            .map { ContextPair(it.key, it.value) }
    }

    /** Exact human correction for [source], normalised the way lettering varies (case, spacing, final stop). */
    fun exactCorrection(corrections: Map<String, String>, source: String): String? {
        if (corrections.isEmpty()) return null
        val wanted = normalise(source)
        return corrections.entries.firstOrNull { normalise(it.key) == wanted }?.value?.takeIf { it.isNotBlank() }
    }

    /** Compact continuity summary of the preceding blocks, oldest dropped first when over budget. */
    fun contextSummary(prior: List<ContextPair>): String {
        val lines = prior.takeLast(CONTEXT_BLOCKS).map {
            "- [${it.role.name}] ${oneLine(it.source).take(160)} => ${oneLine(it.translation).take(160)}"
        }
        var total = lines.sumOf { it.length + 1 }
        var start = 0
        while (total > CONTEXT_CHARS && start < lines.size) total -= lines[start++].length + 1
        return lines.drop(start).joinToString("\n")
    }

    /**
     * Gate one page/batch of answers. [outputs] is by item `i`; a missing entry is an empty answer.
     * [geometry] optionally carries each item's box and the page size for bounds checks.
     */
    fun inspect(
        items: List<RegionItem>,
        outputs: Map<Int, String?>,
        sources: Map<Int, String> = emptyMap(),
        src: Lang,
        tgt: Lang,
        glossary: Map<String, String> = emptyMap(),
        knownGlossary: Map<String, String> = glossary,
        geometry: Map<Int, Pair<IntRect, Pair<Int, Int>>> = emptyMap(),
    ): Map<Int, List<Issue>> {
        val issues = HashMap<Int, MutableList<Issue>>()
        fun flag(i: Int, issue: Issue) {
            val list = issues.getOrPut(i) { ArrayList() }
            if (issue !in list) list += issue
        }
        // The same translation lettered into two different blocks: one of them is the other's line.
        val byOutput = HashMap<String, MutableList<RegionItem>>()
        for (item in items) {
            val out = outputs[item.i]?.trim().orEmpty()
            if (out.length >= 12) byOutput.getOrPut(normalise(out)) { ArrayList() } += item
        }
        for ((_, group) in byOutput) {
            val distinctSources = group.map { normalise(sources[it.i] ?: it.text) }.distinct()
            if (group.size > 1 && distinctSources.size > 1) group.forEach { flag(it.i, Issue.DUPLICATE) }
        }
        for (item in items) {
            val source = (sources[item.i] ?: item.text).trim()
            val out = outputs[item.i]?.trim().orEmpty()
            if (source.isNotBlank() && out.isBlank()) flag(item.i, Issue.EMPTY)
            if (out.isNotBlank()) {
                if (TranslationEcho.isEcho(source, out, src, tgt, item.kind, glossary)) flag(item.i, Issue.ECHO)
                if (tgt == Lang.AR && latinRemains(out, glossary)) flag(item.i, Issue.LATIN_REMAINS)
                if (nameMismatch(source, out, glossary) || hasMarkerOrDuplicatedName(source, out, glossary) ||
                    unrelatedName(source, out, knownGlossary)
                ) flag(item.i, Issue.NAME_MISMATCH)
                if (collapseRepeatedWords(source, out) != out) flag(item.i, Issue.REPEATED_WORD)
                val budget = if (item.maxChars > 0) item.maxChars else maxChars(item.role, source)
                if (source.isNotBlank() && out.length > budget * 2) flag(item.i, Issue.TOO_LONG)
            }
            geometry[item.i]?.let { (box, page) ->
                if (box.width < 8 || box.height < 8) flag(item.i, Issue.TOO_SMALL)
                if (box.left < 0 || box.top < 0 || box.right > page.first || box.bottom > page.second) {
                    flag(item.i, Issue.OUT_OF_BOUNDS)
                }
            }
        }
        return issues
    }

    /**
     * One copy of an immediately repeated word/short phrase inside a single answer ("منتبه منتبه",
     * "خليك منتبه خليك منتبه") — the defect Ahmed sees as a word said twice in one line. The old gate
     * only caught the same whole translation lettered into two blocks, so this slipped through. When the
     * source itself repeats a word ("No, no!", "Wait, wait!") the repetition is the dialogue's own
     * emphasis and the answer is left untouched.
     */
    fun collapseRepeatedWords(source: String, output: String): String {
        if (output.isBlank() || hasAdjacentRepeat(source)) return output
        var text = output
        while (true) {
            val tokens = wordTokens(text)
            var cut: IntRange? = null
            outer@ for (start in tokens.indices) {
                for (len in minOf(3, (tokens.size - start) / 2) downTo 1) {
                    val first = tokens.subList(start, start + len)
                    val second = tokens.subList(start + len, start + 2 * len)
                    if (first.map { it.normalised } != second.map { it.normalised }) continue
                    if (len == 1 && first[0].normalised.length < 2) continue
                    if (len > 1 && first.sumOf { it.normalised.length } < 6) continue
                    // Drop from just after the first copy to the end of the second, keeping any
                    // punctuation that followed the repeat ("منتبه منتبه." -> "منتبه.").
                    cut = first.last().end until second.last().end
                    break@outer
                }
            }
            val range = cut ?: return text
            text = text.removeRange(range).replace(Regex("\\s+([،؟؛.!…:])"), "$1").trim()
        }
    }

    private class WordToken(val start: Int, val end: Int, val normalised: String)

    private fun wordTokens(text: String): List<WordToken> =
        Regex("""[\p{L}\p{N}]+(?:['’][\p{L}]+)?""").findAll(text).map {
            WordToken(it.range.first, it.range.last + 1, normaliseWord(it.value))
        }.toList()

    private fun normaliseWord(word: String): String =
        word.lowercase().replace(Regex("[\\u064B-\\u065F\\u0670\\u0640]"), "")

    /** The source repeats a word/phrase back-to-back itself, so a repeated answer may be faithful. */
    private fun hasAdjacentRepeat(text: String): Boolean {
        val tokens = wordTokens(text).map { it.normalised }
        for (start in tokens.indices) {
            for (len in minOf(3, (tokens.size - start) / 2) downTo 1) {
                if (tokens.subList(start, start + len) == tokens.subList(start + len, start + 2 * len)) return true
            }
        }
        return false
    }

    /** English words left standing inside an Arabic answer (a kept name from the glossary is allowed). */
    private fun latinRemains(output: String, glossary: Map<String, String>): Boolean {
        var text = output
        for (rendering in glossary.values) if (rendering.isNotBlank()) text = text.replace(rendering, " ")
        val latinWords = Regex("[A-Za-z]{3,}").findAll(text).map { it.value }.toList()
        if (latinWords.size < 2) return false
        val latin = latinWords.sumOf { it.length }
        val letters = text.count { it.isLetter() }.coerceAtLeast(1)
        return latin * 4 > letters
    }

    /**
     * A remembered name the source mentions whose exact rendering is not standing in the answer —
     * including the separated-letters form ("ش ي ل د" for "شيلد") a model sometimes letters.
     */
    private fun nameMismatch(source: String, output: String, glossary: Map<String, String>): Boolean {
        if (source.isBlank() || glossary.isEmpty()) return false
        val squashed = output.replace(Regex("\\s+"), "")
        for ((term, rendering) in glossary) {
            if (term.isBlank() || rendering.isBlank() || !mentions(source, term)) continue
            if (rendering in output) continue
            // Standing only with its letters separated ("ش ي ل د") is the defect, not a pass.
            if (rendering.replace(Regex("\\s+"), "") in squashed) return true
            // Surname-only mention answered with the surname's rendering is correct, not a mismatch.
            val words = term.trim().split(Regex("\\s+"))
            val lastRendering = rendering.trim().split(Regex("\\s+")).lastOrNull().orEmpty()
            if (words.size > 1 && lastRendering.isNotBlank() && lastRendering in output) continue
            return true
        }
        return false
    }


    /**
     * A remembered character/organisation name lettered into a block whose source never mentions
     * it: Gemma copied Phil Coulson from earlier caption context into Henry Hayes' label. The
     * prompt glossary is matched-only, so this check needs the known glossary separately. Ordinary
     * glossary terms are excluded by requiring a name-shaped source term.
     */
    private fun unrelatedName(source: String, output: String, knownGlossary: Map<String, String>): Boolean {
        if (source.isBlank() || output.isBlank() || knownGlossary.isEmpty()) return false
        for ((term, rendering) in knownGlossary) {
            val t = term.trim()
            val r = rendering.trim()
            if (t.isBlank() || r.length < 4 || renderingOccurrences(output, r) == 0) continue
            val words = t.split(Regex("\\s+"))
            val nameShaped = words.all { word ->
                val letters = word.filter { it.isLetter() }
                letters.isNotEmpty() && (letters.all { it.isUpperCase() } || letters.first().isUpperCase())
            }
            if (!nameShaped) continue
            if (mentions(source, t)) continue
            val surname = words.lastOrNull()?.trim('.', ',').orEmpty()
            if (surname.length >= 3 && mentions(source, surname)) continue
            return true
        }
        return false
    }

    /** [term] mentioned in [text]: word-boundary, case-insensitive, dotted acronyms with or without dots. */
    fun mentions(text: String, term: String): Boolean {
        val t = term.trim()
        if (t.isEmpty() || text.isEmpty()) return false
        val letters = t.filter { it.isLetter() }
        val pattern = if (Regex("""(?:[A-Za-z]\.){2,}[A-Za-z]?\.?""").matches(t)) {
            letters.map { Regex.escape(it.toString()) }.joinToString("""\.?""") + """\.?"""
        } else Regex.escape(t)
        return Regex("""(?<![A-Za-z])$pattern(?![A-Za-z])""", RegexOption.IGNORE_CASE).containsMatchIn(text)
    }

    private fun significantTokens(text: String): Set<String> =
        text.lowercase().split(Regex("[^\\p{L}\\p{N}]+")).filter { it.length >= 4 }.toSet()

    private fun normalise(text: String): String =
        text.lowercase().replace(Regex("\\s+"), " ").trim().trimEnd('.', '!', '?', '…')

    private fun oneLine(text: String): String = text.replace(Regex("\\s+"), " ").trim()
}
