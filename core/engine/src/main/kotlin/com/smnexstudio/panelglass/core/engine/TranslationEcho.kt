package com.smnexstudio.panelglass.core.engine

import com.smnexstudio.panelglass.core.model.Lang
import com.smnexstudio.panelglass.core.model.RegionKind

/**
 * Conservative detection of a reply that repeats the source instead of translating it.
 *
 * The old checks only recognised CJK script in a non-CJK reply, so an English sentence returned unchanged for an
 * Arabic target looked like a successful translation. This guard also recognises a multi-word exact echo and a
 * sentence with no letters from the target writing system. It deliberately leaves one-word names and sound effects
 * alone: "Batman" and "BOOM" may legitimately stay as written, and a glossary rendering is always allowed.
 */
object TranslationEcho {
    fun isEcho(
        source: String,
        output: String,
        src: Lang,
        tgt: Lang,
        kind: RegionKind,
        glossary: Map<String, String> = emptyMap(),
    ): Boolean {
        if (src == tgt || kind == RegionKind.SFX || source.isBlank() || output.isBlank()) return false

        val sourceTokens = tokens(source)
        val outputTokens = tokens(output)
        if (sourceTokens.isEmpty() || outputTokens.isEmpty()) return false
        if (glossary.values.any { tokens(it) == outputTokens }) return false
        // A title-case name phrase ("Bruce Wayne", "Daily Planet") may legitimately stay in Latin script. All-caps
        // comic lettering does not get this exemption, because ordinary dialogue is lettered that way too.
        if (sourceTokens == outputTokens && sourceTokens.size in 2..3 &&
            source.trim().split(Regex("\\s+")).all { it.matches(Regex("[A-Z][a-z]+")) }
        ) return false

        // A repeated multi-word line is an echo even when source and target share Latin script (English -> Spanish).
        if (sourceTokens == outputTokens && sourceTokens.size >= 2) return true

        val letters = output.codePoints().filter { Character.isLetter(it) }.toArray()
        if (letters.size < 4) return false
        val targetScripts = scriptsFor(tgt)
        if (letters.any { Character.UnicodeScript.of(it) in targetScripts }) return false

        val latin = letters.count { Character.UnicodeScript.of(it) == Character.UnicodeScript.LATIN }
        // Two Latin words with no target-script letter are a sentence/name phrase left untranslated. One word is
        // left alone because it is commonly a character or place name.
        if (latin * 2 > letters.size) return outputTokens.size >= 2

        // A whole line in another non-Latin script (Japanese returned for Arabic, Korean for Japanese, and so on)
        // has no target-script letters at all.
        return true
    }

    /** Writing systems normally used by [lang], excluding Latin names/brands that may appear inside a translation. */
    fun scriptsFor(lang: Lang): Set<Character.UnicodeScript> = when (lang) {
        Lang.JA -> setOf(
            Character.UnicodeScript.HAN,
            Character.UnicodeScript.HIRAGANA,
            Character.UnicodeScript.KATAKANA,
        )
        Lang.KO -> setOf(Character.UnicodeScript.HANGUL, Character.UnicodeScript.HAN)
        Lang.ZH, Lang.ZH_TW -> setOf(Character.UnicodeScript.HAN)
        Lang.RU -> setOf(Character.UnicodeScript.CYRILLIC)
        Lang.TH -> setOf(Character.UnicodeScript.THAI)
        Lang.AR -> setOf(Character.UnicodeScript.ARABIC)
        Lang.HI -> setOf(Character.UnicodeScript.DEVANAGARI)
        else -> setOf(Character.UnicodeScript.LATIN)
    }

    private fun tokens(text: String): List<String> =
        text.lowercase().split(Regex("[^\\p{L}\\p{N}]+")).filter { it.isNotEmpty() }
}
