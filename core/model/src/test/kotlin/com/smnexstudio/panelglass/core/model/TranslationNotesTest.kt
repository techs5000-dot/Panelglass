package com.smnexstudio.panelglass.core.model

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNotEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

class TranslationNotesTest {
    private fun term(source: String, target: String, pronoun: Pronoun? = null) =
        GlossaryEntry(seriesKey = "s", source = source, target = target, pronoun = pronoun)

    @Test
    fun charactersComeFirstThenSeriesThenGlobalNotes() {
        val notes = TranslationNotes.compose(
            listOf(term("ユキ", "Yuki", Pronoun.SHE), term("先輩", "senpai"), term("レン", "Ren", Pronoun.HE)),
            series = "Ren and Yuki are siblings.",
            global = "Keep honorifics.",
        )
        assertEquals(
            "Characters:\n- Yuki (ユキ): female, she/her\n- Ren (レン): male, he/him\nRen and Yuki are siblings.\nKeep honorifics.",
            notes,
        )
    }

    @Test
    fun aTermWithoutPronounIsNotACharacter() {
        assertEquals("", TranslationNotes.compose(listOf(term("先輩", "senpai")), "", ""))
    }

    @Test
    fun aNameKeptAsWrittenIsNotRepeated() {
        assertEquals("Characters:\n- Kai: they/them, no gendered forms", TranslationNotes.compose(listOf(term("Kai", "Kai", Pronoun.THEY)), "", " "))
    }

    @Test
    fun eachNoteIsCapped() {
        val long = "x".repeat(TranslationNotes.MAX_CHARS + 50)
        assertEquals(TranslationNotes.MAX_CHARS * 2 + 1, TranslationNotes.compose(emptyList(), long, long).length)
    }

    @Test
    fun theUntouchedDefaultFollowsTheLanguagePair() {
        // The historical wording is preserved for the pair it was written for.
        assertEquals(TranslationNotes.DEFAULT, TranslationNotes.defaultFor(Lang.JA, Lang.EN))
        assertEquals(TranslationNotes.DEFAULT, TranslationNotes.forPair(TranslationNotes.DEFAULT, Lang.KO, Lang.EN))

        val arabic = TranslationNotes.forPair(TranslationNotes.DEFAULT, Lang.EN, Lang.AR)
        assertTrue(arabic.contains("Natural, casual Arabic dialogue"), arabic)
        assertFalse(arabic.contains("English dialogue"), arabic)
        assertFalse(arabic.contains("senpai"), arabic)

        // The default block may sit after character/series notes; only that block is adapted.
        val composed = "Characters:\n- Bruce: male, he/him\n" + TranslationNotes.DEFAULT
        val adapted = TranslationNotes.forPair(composed, Lang.EN, Lang.AR)
        assertTrue(adapted.startsWith("Characters:\n- Bruce: male, he/him\n"), adapted)
        assertTrue(adapted.contains("Arabic dialogue"), adapted)

        // The reader's own wording is never rewritten.
        assertEquals("Keep honorifics.", TranslationNotes.forPair("Keep honorifics.", Lang.EN, Lang.AR))
    }

    @Test
    fun resolvedConfigCarriesTheSelectedModelForCacheIdentity() {
        val settings = Settings(
            engineId = EngineId.GEMINI,
            models = mapOf(EngineId.GEMINI to "gemini-test-model"),
        )
        assertEquals("gemini-test-model", settings.resolve(null).engineModel)
        // A per-site engine override resolves that engine's model, not the global engine's.
        val site = Site(name = "x", url = "https://example.com/", engineId = EngineId.CUSTOM)
        assertEquals("", settings.resolve(site).engineModel)
    }

    @Test
    fun sfxCacheKeyChangesWithItsVariant() {
        val a = SfxCacheEntry.keyOf("boom", Lang.EN, Lang.AR, "GEMINI|model-a|digest")
        val b = SfxCacheEntry.keyOf("boom", Lang.EN, Lang.AR, "GEMINI|model-b|digest")
        assertNotEquals(a, b)
        assertTrue(a.startsWith("boom|en|ar|v2|"), a)
    }

    @Test
    fun patchCacheIdentityChangesWithModelModesAndNotes() {
        val base = TranslateConfig(
            src = Lang.EN,
            tgt = Lang.AR,
            engineId = EngineId.GEMINI,
            engineModel = "model-a",
            glossary = linkedMapOf("Batman" to "باتمان", "Gotham" to "غوثام"),
            notes = TranslationNotes.DEFAULT,
        )
        val identity = TranslationCacheIdentity.patchVariant(base)
        assertNotEquals(identity, TranslationCacheIdentity.patchVariant(base.copy(engineModel = "model-b")))
        assertNotEquals(identity, TranslationCacheIdentity.patchVariant(base.copy(sfxMode = SfxMode.SKIP)))
        assertNotEquals(identity, TranslationCacheIdentity.patchVariant(base.copy(freeTextMode = FreeTextMode.OFF)))
        assertNotEquals(identity, TranslationCacheIdentity.patchVariant(base.copy(notes = "Use Egyptian dialect.")))
        // Glossary order does not matter, and the adapted default is the same instruction as the stored default.
        assertEquals(
            identity,
            TranslationCacheIdentity.patchVariant(
                base.copy(
                    glossary = linkedMapOf("Gotham" to "غوثام", "Batman" to "باتمان"),
                    notes = TranslationNotes.defaultFor(Lang.EN, Lang.AR),
                ),
            ),
        )
    }

    @Test
    fun aGlossaryTermIsTrimmedAndCut() {
        val long = "x".repeat(GlossaryEntry.MAX_CHARS + 40)
        val e = term("  ミナ  ", long).capped()
        assertEquals("ミナ", e.source)
        assertEquals(GlossaryEntry.MAX_CHARS, e.target.length)
        // A name is untouched.
        assertEquals(term("ミナ", "Mina"), term("ミナ", "Mina").capped())
    }
}
