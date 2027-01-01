package com.smnexstudio.panelglass.core.engine

import com.smnexstudio.panelglass.core.model.ContextPair
import com.smnexstudio.panelglass.core.model.IntRect
import com.smnexstudio.panelglass.core.model.Lang
import com.smnexstudio.panelglass.core.model.RegionItem
import com.smnexstudio.panelglass.core.model.RegionKind
import com.smnexstudio.panelglass.core.model.TextRole
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Reference-page regression cases, reduced to the labels/names that kept failing (no page image and no
 * dialogue reproduced): a place title left in English, a carrier title overlapped by residue, an empty
 * caption strip, and S.H.I.E.L.D. re-decided or lettered as separated letters.
 */
class TranslationQualityTest {
    private fun item(i: Int, kind: RegionKind, text: String) =
        RegionItem(i, "page", kind, text, order = i, role = TranslationQuality.roleOf(kind, text), maxChars = TranslationQuality.maxChars(TranslationQuality.roleOf(kind, text), text))

    @Test
    fun captionLabelsAreTitlesNotDialogue() {
        assertEquals(TextRole.TITLE, TranslationQuality.roleOf(RegionKind.CAPTION, "STAMFORD, CONNECTICUT."))
        assertEquals(TextRole.TITLE, TranslationQuality.roleOf(RegionKind.CAPTION, "BATTLECARRIER PERICLES."))
        assertEquals(TextRole.CAPTION, TranslationQuality.roleOf(RegionKind.CAPTION, "Meanwhile, the satellite fell."))
        assertEquals(TextRole.DIALOGUE, TranslationQuality.roleOf(RegionKind.ENCLOSED, "Stay sharp."))
        assertEquals(TextRole.SIGN, TranslationQuality.roleOf(RegionKind.IN_SCENE, "DEPARTMENT OF DEFENSE"))
        assertEquals(TextRole.SFX, TranslationQuality.roleOf(RegionKind.SFX, "BOOM"))
    }

    @Test
    fun onlyMatchedGlossaryAndCorrectionsAreSent() {
        val glossary = mapOf("S.H.I.E.L.D." to "شيلد", "Mockingbird" to "موكينغبيرد", "Batman" to "باتمان")
        val matched = TranslationQuality.matchedGlossary(glossary, listOf("S.H.I.E.L.D. AGENT MAY.", "Stay sharp."))
        assertEquals(mapOf("S.H.I.E.L.D." to "شيلد"), matched)
        // A crop being read has unknown text, so its names cannot be matched yet.
        assertEquals(glossary, TranslationQuality.matchedGlossary(glossary, listOf(""), includeAll = true))

        val corrections = mapOf(
            "Mockingbird, stay sharp." to "موكينغبيرد، خليكي منتبهة.",
            "The satellite fell." to "القمر الصناعي وقع.",
        )
        assertEquals(
            listOf("Mockingbird, stay sharp."),
            TranslationQuality.matchedCorrections(corrections, listOf("Mockingbird, wait.")).map { it.source },
        )
        assertEquals("موكينغبيرد، خليكي منتبهة.", TranslationQuality.exactCorrection(corrections, "mockingbird, stay sharp"))
    }

    @Test
    fun contextSummaryKeepsTheLastBlocksWithinBudget() {
        val prior = (1..12).map { ContextPair("line $it", "سطر $it", TextRole.DIALOGUE) }
        val summary = TranslationQuality.contextSummary(prior)
        assertTrue(summary.lines().size <= TranslationQuality.CONTEXT_BLOCKS)
        assertTrue(summary.contains("line 12"))
        assertTrue(!summary.contains("line 1 "))
    }

    @Test
    fun gateFlagsTheKnownPageDefects() {
        val items = listOf(
            item(0, RegionKind.CAPTION, "STAMFORD, CONNECTICUT."),
            item(1, RegionKind.CAPTION, "BATTLECARRIER PERICLES."),
            item(2, RegionKind.CAPTION, "BOBBI MORSE (A.K.A. MOCKINGBIRD)."),
            item(3, RegionKind.CAPTION, "S.H.I.E.L.D. AGENT MELINDA MAY."),
            item(4, RegionKind.ENCLOSED, "Stay sharp, both of you."),
            item(5, RegionKind.ENCLOSED, "We are not the only ones."),
        )
        val glossary = mapOf("S.H.I.E.L.D." to "شيلد", "Mockingbird" to "موكينغبيرد")
        val issues = TranslationQuality.inspect(
            items = items,
            outputs = mapOf(
                0 to "STAMFORD, CONNECTICUT.",
                1 to "حاملة المعركة بيريكليس BATTLECARRIER PERICLES",
                2 to "",
                3 to "عميلة ش ي ل د ميليندا ماي.",
                4 to "خليكم منتبهين.",
                5 to "خليكم منتبهين.",
            ),
            src = Lang.EN, tgt = Lang.AR, glossary = glossary,
            geometry = mapOf(0 to (IntRect(-5, 0, 200, 40) to (1000 to 1500))),
        )
        assertTrue(TranslationQuality.Issue.ECHO in issues.getValue(0))
        assertTrue(TranslationQuality.Issue.OUT_OF_BOUNDS in issues.getValue(0))
        assertTrue(TranslationQuality.Issue.LATIN_REMAINS in issues.getValue(1))
        assertTrue(TranslationQuality.Issue.EMPTY in issues.getValue(2))
        assertTrue(TranslationQuality.Issue.NAME_MISMATCH in issues.getValue(3))
        assertTrue(TranslationQuality.Issue.DUPLICATE in issues.getValue(4))
        assertTrue(TranslationQuality.Issue.DUPLICATE in issues.getValue(5))
    }

    @Test
    fun repeatedWordInsideOneLineIsCollapsedAndFlagged() {
        // Ahmed's defect: one word said twice inside the same line, not two blocks sharing a line.
        assertEquals(
            "خليك منتبه.",
            TranslationQuality.collapseRepeatedWords("Stay sharp.", "خليك منتبه منتبه."),
        )
        assertEquals(
            "خليك منتبه دلوقتي",
            TranslationQuality.collapseRepeatedWords("Stay sharp now.", "خليك منتبه خليك منتبه دلوقتي"),
        )
        assertEquals(
            "لا!",
            TranslationQuality.collapseRepeatedWords("No!", "لا، لا!"),
        )
        val issues = TranslationQuality.inspect(
            listOf(item(0, RegionKind.ENCLOSED, "Stay sharp.")),
            mapOf(0 to "خليك منتبه منتبه."),
            src = Lang.EN, tgt = Lang.AR,
        )
        assertTrue(TranslationQuality.Issue.REPEATED_WORD in issues.getValue(0))
    }

    @Test
    fun intentionalRepetitionInTheSourceIsKept() {
        assertEquals(
            "لا، لا!",
            TranslationQuality.collapseRepeatedWords("No, no!", "لا، لا!"),
        )
        assertEquals(
            "استنى، استنى!",
            TranslationQuality.collapseRepeatedWords("Wait, wait!", "استنى، استنى!"),
        )
        // No repeat at all: untouched.
        assertEquals(
            "خليك منتبه يا ماي.",
            TranslationQuality.collapseRepeatedWords("Stay sharp, May.", "خليك منتبه يا ماي."),
        )
    }

    @Test
    fun gateFlagsInternalMarkersAndDuplicatedNames() {
        val items = listOf(
            item(0, RegionKind.FREE, "S.H.I.E.L.D. AGENT MELINDA MAY."),
            item(1, RegionKind.FREE, "JEMMA SIMMONS, PHD."),
        )
        val issues = TranslationQuality.inspect(
            items,
            mapOf(
                0 to "(SIGN) شيلد وكالة شيلد ووكيلة ميليندا ماي",
                1 to "(SIGN) جيما سيمونز، سيمونز، دكتوراه",
            ),
            src = Lang.EN, tgt = Lang.AR,
            glossary = mapOf("S.H.I.E.L.D." to "شيلد", "JEMMA SIMMONS" to "جيما سيمونز"),
        )
        assertTrue(TranslationQuality.Issue.NAME_MISMATCH in issues.getValue(0))
        assertTrue(TranslationQuality.Issue.NAME_MISMATCH in issues.getValue(1))
        assertEquals("وكالة شيلد", TranslationQuality.stripInternalMarkers("(SIGN) وكالة شيلد"))
    }


    @Test
    fun gateFlagsANameBorrowedFromEarlierContext() {
        // Henry Hayes' label came back as Phil Coulson, a name from an earlier caption. The
        // prompt glossary is matched-only, so the gate needs the known glossary to see it.
        val known = mapOf(
            "HENRY HAYES" to "هينري هايز",
            "DEATHLOK" to "ديثلوك",
            "PHIL COULSON" to "فيل كولسون",
        )
        val issues = TranslationQuality.inspect(
            listOf(item(0, RegionKind.FREE, "HENRY HAYES (A.K.A. DEATHLOK).")),
            mapOf(0 to "وكيل فيل كولسون."),
            src = Lang.EN, tgt = Lang.AR,
            glossary = mapOf("HENRY HAYES" to "هينري هايز", "DEATHLOK" to "ديثلوك"),
            knownGlossary = known,
        )
        assertTrue(TranslationQuality.Issue.NAME_MISMATCH in issues.getValue(0))
    }

    @Test
    fun gatePassesACleanPageAndFlagsRunawayLength() {
        val items = listOf(
            item(0, RegionKind.CAPTION, "STAMFORD, CONNECTICUT."),
            item(1, RegionKind.ENCLOSED, "Stay sharp."),
        )
        val clean = TranslationQuality.inspect(
            items, mapOf(0 to "ستامفورد، كونيتيكت.", 1 to "خليك منتبه."),
            src = Lang.EN, tgt = Lang.AR,
        )
        assertTrue(clean.isEmpty())
        val long = TranslationQuality.inspect(
            items, mapOf(0 to "ستامفورد، كونيتيكت.", 1 to "خليك منتبه ".repeat(40)),
            src = Lang.EN, tgt = Lang.AR,
        )
        assertTrue(TranslationQuality.Issue.TOO_LONG in long.getValue(1))
    }
}
