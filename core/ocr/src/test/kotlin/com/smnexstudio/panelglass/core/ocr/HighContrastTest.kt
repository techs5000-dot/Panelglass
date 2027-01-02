package com.smnexstudio.panelglass.core.ocr

import com.smnexstudio.panelglass.core.model.IntRect
import com.smnexstudio.panelglass.core.model.TextLine
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

class HighContrastTest {
    private val black = 0xFF000000.toInt()
    private val white = 0xFFFFFFFF.toInt()

    /** [ink] pixels out of 100 in [inkColor], the rest [bg]. */
    private fun crop(ink: Int, inkColor: Int, bg: Int) = IntArray(100) { if (it < ink) inkColor else bg }

    @Test
    fun darkLetteringOnLightStaysBlackOnWhite() {
        val out = HighContrast.binarize(crop(20, 0xFF202020.toInt(), 0xFFF0F0F0.toInt()))!!
        assertEquals(20, out.count { it == black })
    }

    /** Narration in white (or a light colour) on dark art comes out as black ink on white for ML Kit. */
    @Test
    fun lightLetteringOnDarkIsInverted() {
        val out = HighContrast.binarize(crop(25, 0xFFF0E070.toInt(), 0xFF101028.toInt()))!!
        assertEquals(25, out.count { it == black })
        assertEquals(black, out[0])
        assertEquals(white, out[99])
    }

    /** A tight white-on-dark crop: lettering is the majority, but the dark border is still background. */
    @Test
    fun tightWhiteOnDarkCropUsesTheBorderAsBackground() {
        val w = 10
        val h = 10
        val px = IntArray(w * h) { white }
        for (x in 0 until w) { px[x] = black; px[(h - 1) * w + x] = black }
        for (y in 0 until h) { px[y * w] = black; px[y * w + w - 1] = black }
        val out = HighContrast.binarize(px, w, h)!!
        assertEquals(white, out[0], "dark background becomes white")
        assertEquals(black, out[5 * w + 5], "white lettering becomes black ink")
    }

    @Test
    fun weakFragmentsEarnAContrastPassAndOnlyABetterReadingWins() {
        val box = IntRect(0, 0, 100, 30)
        val weak = listOf(TextLine(box, "Th", confidence = 0.4f))
        val strong = listOf(TextLine(box, "The city sleeps", confidence = 0.92f))
        assertTrue(OcrReadingChoice.needsContrast(weak))
        assertTrue(!OcrReadingChoice.needsContrast(strong))
        assertTrue(OcrReadingChoice.preferContrast(weak, strong))
        assertTrue(!OcrReadingChoice.preferContrast(strong, weak))
    }

    @Test
    fun aFlatCropHasNothingToSeparate() {
        assertNull(HighContrast.binarize(IntArray(100) { 0xFF808080.toInt() }))
        assertNull(HighContrast.binarize(IntArray(0)))
    }
}
