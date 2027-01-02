package com.smnexstudio.panelglass.core.ocr

import com.smnexstudio.panelglass.core.model.IntRect
import com.smnexstudio.panelglass.core.model.Lang
import com.smnexstudio.panelglass.core.model.TextLine
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

class EnglishPpOcrTest {
    @Test
    fun downloadedEnglishOcrStillReadsFreeTextWhenVisionEngineReadsDialogue() {
        // Gemini reads dialogue crops itself; that must not bypass the downloaded caption OCR.
        assertTrue(EnglishPpOcr.readsFreeTextForVisionEngine(Lang.EN, available = true, BoxKind.TEXT_FREE))
        assertFalse(EnglishPpOcr.readsFreeTextForVisionEngine(Lang.EN, available = true, BoxKind.TEXT_BUBBLE))
        assertFalse(EnglishPpOcr.readsFreeTextForVisionEngine(Lang.EN, available = false, BoxKind.TEXT_FREE))
        assertFalse(EnglishPpOcr.readsFreeTextForVisionEngine(Lang.JA, available = true, BoxKind.TEXT_FREE))
    }
    @Test
    fun longCaptionKeepsNaturalWidthInsteadOfFixed320Squeeze() {
        // A long one-line caption at roughly 10:1 must reach the model wider than 320 px.
        assertTrue(EnglishPpOcr.inputWidth(width = 620, height = 62) > 320)
        assertEquals(480, EnglishPpOcr.inputWidth(width = 620, height = 62))
        assertEquals(EnglishPpOcr.MAX_INPUT_WIDTH, EnglishPpOcr.inputWidth(width = 5000, height = 50))
    }

    @Test
    fun exceptionallyLongLineIsSplitWithOverlap() {
        val segments = EnglishPpOcr.segments(width = 3000, height = 50)
        assertTrue(segments.size > 1)
        assertEquals(0, segments.first().first)
        assertEquals(2999, segments.last().last)
        for (i in 1 until segments.size) {
            assertTrue(segments[i].first < segments[i - 1].last, "segments overlap")
        }
        assertEquals(
            "BOBBI MORSE (A.K.A. MOCKINGBIRD)",
            EnglishPpOcr.joinSegments(listOf("BOBBI MORSE (A.K.A.", "(A.K.A. MOCKINGBIRD)")),
        )
        // The overlap word read with different case/punctuation is still one word in the line.
        assertEquals(
            "STAMFORD, CONNECTICUT,",
            EnglishPpOcr.joinSegments(listOf("STAMFORD, CONNECTICUT,", "connecticut.")),
        )
    }

    @Test
    fun dictionaryParserKeepsQuotedPunctuation() {
        val yaml = """
            PostProcess:
              name: CTCLabelDecode
              character_dict:
              - '0'
              - A
              - '!'
              - ''''
              - (
              - .
            Other:
              ignored: true
        """.trimIndent()
        assertEquals(listOf("0", "A", "!", "'", "(", "."), EnglishPpOcr.parseDictionary(yaml))
    }

    @Test
    fun ctcDecodeCollapsesRepeatsAndKeepsDottedAcronym() {
        val dictionary = listOf("S", ".", "H", "I", "E", "L", "D")
        val classes = dictionary.size + 2 // blank + dictionary + space
        fun step(label: Int): FloatArray = FloatArray(classes) { if (it == label) 0.99f else 0.001f }
        // S S . H . I . E . L . D .  (the doubled S is one CTC character)
        val labels = listOf(1, 1, 2, 3, 2, 4, 2, 5, 2, 6, 2, 7, 2)
        val scores = labels.flatMap { step(it).asIterable() }.toFloatArray()
        val decoded = EnglishPpOcr.decode(scores, labels.size, classes, dictionary)
        assertEquals("S.H.I.E.L.D.", decoded.text)
        assertTrue(decoded.score > 0.9f)
    }

    @Test
    fun ppOcrWinsFreeTextAndWeakDialogueButNotStrongDialogue() {
        val box = IntRect(0, 0, 300, 40)
        val strongMl = listOf(TextLine(box, "WE HAVE TO MOVE NOW", confidence = 0.95f))
        val pp = listOf(TextLine(box, "STAMFORD, CONNECTICUT", confidence = 0.98f))
        assertTrue(EnglishPpOcr.preferPpOcr(strongMl, pp, freeText = true))
        assertFalse(EnglishPpOcr.preferPpOcr(strongMl, pp, freeText = false))

        val weakMl = listOf(TextLine(box, "STAMF", confidence = 0.4f))
        assertTrue(EnglishPpOcr.preferPpOcr(weakMl, pp, freeText = false))

        val unsurePp = listOf(TextLine(box, "STAMFORD, CONNECTICUT", confidence = 0.4f))
        assertFalse(EnglishPpOcr.preferPpOcr(weakMl, unsurePp, freeText = true))

        // A partial PP-OCR caption must not replace a fuller ML Kit reading: the alias alone
        // is not the whole A.K.A. label.
        val fullMl = listOf(TextLine(box, "BOBBI MORSE (A.K.A. MOCKINGBIRD)", confidence = 0.95f))
        val aliasOnly = listOf(TextLine(box, "MOCKINGBIRD", confidence = 0.99f))
        assertFalse(EnglishPpOcr.preferPpOcr(fullMl, aliasOnly, freeText = true))
    }
}
