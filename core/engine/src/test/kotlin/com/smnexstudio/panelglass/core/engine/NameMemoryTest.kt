package com.smnexstudio.panelglass.core.engine

import com.smnexstudio.panelglass.core.engine.llm.LlmContract
import com.smnexstudio.panelglass.core.engine.local.LocalPrompt
import com.smnexstudio.panelglass.core.model.Lang
import com.smnexstudio.panelglass.core.model.RegionItem
import com.smnexstudio.panelglass.core.model.RegionKind
import com.smnexstudio.panelglass.core.model.TranslateRequest
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

/**
 * Name memory for English-to-Arabic comics: names introduced in captions are remembered with one
 * Arabic spelling and never translated by meaning, ordinary phrases are not learned as names, and
 * a remembered spelling is enforced on the model's output.
 */
class NameMemoryTest {
    // The shape of a real introduction page: place caption, agent labels, an A.K.A. codename.
    private val page = listOf(
        "STAMFORD, CONNECTICUT." to RegionKind.FREE,
        "SO, FITZ, HOW MUCH DAMAGE DO YOU FIGURE A DEFUNCT HYDRA SPY SATELLITE MAKES?" to RegionKind.ENCLOSED,
        "S.H.I.E.L.D. AGENT MELINDA MAY." to RegionKind.FREE,
        "LEO FITZ." to RegionKind.FREE,
        "BATTLECARRIER PERICLES." to RegionKind.CAPTION,
        "S.H.I.E.L.D. AGENT PHIL COULSON." to RegionKind.FREE,
        "JEMMA SIMMONS, PHD." to RegionKind.FREE,
        "BOBBI MORSE (A.K.A. MOCKINGBIRD)." to RegionKind.FREE,
        "DEPARTMENT OF DEFENSE." to RegionKind.ENCLOSED,
        "HENRY HAYES (A.K.A. DEATHLOK)." to RegionKind.FREE,
    )

    @Test
    fun detectsIntroducedNamesWithStableArabicSpellings() {
        val learned = NameMemory.detect(page, emptyMap()).associate { it.source to it.target }
        assertEquals("موكينغبيرد", learned["MOCKINGBIRD"])
        assertEquals("ديثلوك", learned["DEATHLOK"])
        assertEquals("ميليندا ماي", learned["MELINDA MAY"])
        assertEquals("ليو فيتز", learned["LEO FITZ"])
        assertEquals("فيل كولسون", learned["PHIL COULSON"])
        assertEquals("بوبي مورس", learned["BOBBI MORSE"])
        assertEquals("جيما سيمونز", learned["JEMMA SIMMONS"])
        assertEquals("هينري هايز", learned["HENRY HAYES"])
        // A dotted acronym is remembered by sound too, so it letters as Arabic like every name.
        assertEquals("شيلد", learned["S.H.I.E.L.D."])
        assertTrue(learned.keys.any { it.contains("PERICLES") }, learned.toString())
        assertTrue(learned.keys.any { it.contains("STAMFORD") }, learned.toString())
    }

    @Test
    fun doesNotLearnPhrasesOrDialogueAsNames() {
        val learned = NameMemory.detect(page, emptyMap()).map { it.source }
        assertTrue(learned.none { it.contains("DEPARTMENT") }, learned.toString())
        assertTrue(learned.none { it.contains("DAMAGE") || it.contains("SATELLITE") }, learned.toString())
        assertTrue(learned.none { it == "AGENT" || it == "PHD" }, learned.toString())
        // A narration sentence in a caption is a sentence, however short its words are.
        val narration = NameMemory.detect(
            listOf("MEANWHILE, BACK AT THE BASE." to RegionKind.CAPTION, "GROUND TEAMS BE ADVISED..." to RegionKind.ENCLOSED),
            emptyMap(),
        )
        assertTrue(narration.isEmpty(), narration.toString())
    }

    @Test
    fun rememberedNamesAreNeverRelearnedOrOverwritten() {
        val existing = mapOf("Mockingbird" to "موكينغبيرد", "LEO FITZ" to "ليو فيتز")
        val learned = NameMemory.detect(page, existing).map { it.source.uppercase() }
        assertTrue("MOCKINGBIRD" !in learned && "LEO FITZ" !in learned, learned.toString())
    }

    @Test
    fun transliterationKeepsNamesAsNames() {
        assertEquals("موكينغبيرد", NameMemory.transliterate("Mockingbird"))
        assertEquals("ديثلوك", NameMemory.transliterate("Deathlok"))
        assertEquals("فيتز", NameMemory.transliterate("Fitz"))
        assertEquals("جيما سيمونز", NameMemory.transliterate("Jemma Simmons"))
        assertEquals("ستامفورد", NameMemory.transliterate("Stamford"))
    }

    @Test
    fun enforceReplacesLatinNamesWithTheRememberedSpelling() {
        val glossary = mapOf("Mockingbird" to "موكينغبيرد", "Melinda May" to "ميليندا ماي")
        assertEquals(
            "موكينغبيرد، ابقي يقظة",
            NameMemory.enforce("MOCKINGBIRD, STAY SHARP", "Mockingbird، ابقي يقظة", glossary),
        )
        // Surname alone in Latin is still the remembered name.
        assertEquals(
            "لا تتقني عليّ يا ماي",
            NameMemory.enforce("NOT TO GET TECHNICAL ON ME, MAY...", "لا تتقني عليّ يا May", glossary),
        )
        // Already remembered spelling: untouched. No glossary term in the source: untouched.
        assertEquals("موكينغبيرد هنا", NameMemory.enforce("MOCKINGBIRD IS HERE", "موكينغبيرد هنا", glossary))
        assertEquals("May flowers", NameMemory.enforce("FLOWERS", "May flowers", glossary))
    }

    @Test
    fun acronymSpellingIsOneNameHoweverThePagePunctuatesIt() {
        // Learned once under the canonical dotted spelling; the undotted form is the same name.
        val learned = NameMemory.detect(
            listOf("S.H.I.E.L.D AGENT MELINDA MAY." to RegionKind.FREE),
            mapOf("S.H.I.E.L.D." to "شيلد"),
        ).map { it.source }
        assertTrue(learned.none { it.contains("S.H.I.E.L.D") || it == "SHIELD" }, learned.toString())
        val glossary = mapOf("S.H.I.E.L.D." to "شيلد")
        // Latin left by the model, dotted or not, becomes the remembered spelling.
        assertEquals("عميلة شيلد، ميليندا ماي", NameMemory.enforce("S.H.I.E.L.D. AGENT MELINDA MAY.", "عميلة SHIELD، ميليندا ماي", glossary))
        assertEquals("عميلة شيلد", NameMemory.enforce("SHIELD AGENT", "عميلة S.H.I.E.L.D", glossary))
        // A near-miss Arabic spelling the model invented is corrected to the remembered one.
        assertEquals("شيلد، العميلة ميليندا ماي", NameMemory.enforce("S.H.I.E.L.D. AGENT MELINDA MAY.", "شيلدو، العميلة ميليندا ماي", glossary))
        assertEquals("شيلد هنا", NameMemory.enforce("S.H.I.E.L.D. IS HERE", "شيلد هنا", glossary))
        // Gemma's Arabic spoken forms are the same acronym, not a new name: letter names with
        // dots, and a by-ear spelling. TranslationEcho cannot see either (no Latin remains).
        assertEquals(
            "وكيلة شيلد ميليندا ماي",
            NameMemory.enforce(
                "S.H.I.E.L.D. AGENT MELINDA MAY.",
                "ش.د.إ.ل.د، وكيلة شللودو، وكيلة ميليندا ماي",
                mapOf("S.H.I.E.L.D." to "شيلد", "MELINDA MAY" to "ميليندا ماي"),
            ),
        )
    }

    @Test
    fun internalRoleMarkersAndNameExpansionAreRemoved() {
        // Ahmed's device page: the internal SIGN role leaked into every caption, and the model
        // expanded one source mention into the name twice (agency + name, full name + surname).
        val glossary = mapOf(
            "S.H.I.E.L.D." to "شيلد",
            "JEMMA SIMMONS" to "جيما سيمونز",
            "BOBBI MORSE" to "بوبي مورس",
            "Mockingbird" to "موكينغبيرد",
        )
        assertEquals(
            "وكالة شيلد ووكيلة ميليندا ماي",
            NameMemory.enforce(
                "S.H.I.E.L.D. AGENT MELINDA MAY.",
                "(SIGN) شيلدو وكالة شيلدو ووكيلة ميليندا ماي",
                glossary,
            ),
        )
        assertEquals(
            "جيما سيمونز، دكتوراه",
            NameMemory.enforce("JEMMA SIMMONS, PHD.", "(SIGN) جيما سيمونز، سيمونز، دكتوراه", glossary),
        )
        assertEquals(
            "بوبي مورس (المعروف باسم موكينغبيرد).",
            NameMemory.enforce(
                "BOBBI MORSE (A.K.A. MOCKINGBIRD).",
                "(SIGN) بوبي مورس (الاسم المستعار، موكينغبيرد).",
                glossary,
            ),
        )
        // A source that really mentions the name twice keeps both mentions.
        assertEquals(
            "شيلد هنا وشيلد هناك",
            NameMemory.enforce("S.H.I.E.L.D. HERE, S.H.I.E.L.D. THERE", "شيلد هنا وشيلد هناك", glossary),
        )
    }


    @Test
    fun structuredLabelsDoNotGoToGemma() {
        // Ahmed's Gemma page, reduced to the label shapes: expansion, a dropped A.K.A. name,
        // a surname repeated after the full name, and a name borrowed from earlier context.
        val glossary = NameMemory.detect(page, emptyMap()).associate { it.source to it.target }
        assertEquals(
            "وكيلة شيلد ميليندا ماي.",
            NameMemory.labelTranslation(
                "S.H.I.E.L.D. AGENT MELINDA MAY.", RegionKind.FREE, glossary,
                notes = "- MELINDA MAY: female, she/her",
            ),
        )
        assertEquals(
            "وكيل شيلد فيل كولسون.",
            NameMemory.labelTranslation(
                "S.H.I.E.L.D. AGENT PHIL COULSON.", RegionKind.FREE, glossary,
                notes = "- PHIL COULSON: male, he/him",
            ),
        )
        assertEquals(
            "جيما سيمونز، دكتوراه في العلوم.",
            NameMemory.labelTranslation("JEMMA SIMMONS, PHD.", RegionKind.FREE, glossary),
        )
        assertEquals(
            "بوبي مورس (المعروف باسم موكينغبيرد).",
            NameMemory.labelTranslation("BOBBI MORSE (A.K.A. MOCKINGBIRD).", RegionKind.FREE, glossary),
        )
        assertEquals(
            "هينري هايز (المعروف باسم ديثلوك).",
            NameMemory.labelTranslation("HENRY HAYES (A.K.A. DEATHLOK).", RegionKind.FREE, glossary),
        )
        assertTrue(
            NameMemory.labelTranslation("STAMFORD, CONNECTICUT.", RegionKind.FREE, glossary)
                ?.startsWith("ستامفورد") == true,
        )
        val battlecarrier = NameMemory.labelTranslation("BATTLECARRIER PERICLES.", RegionKind.CAPTION, glossary)
        assertTrue(battlecarrier != null && battlecarrier.contains(' ') && battlecarrier.none { it in 'A'..'Z' }, battlecarrier.toString())
        // A narration sentence is not a structured label and stays with the engine.
        assertEquals(
            null,
            NameMemory.labelTranslation("MEANWHILE, BACK AT THE BASE.", RegionKind.CAPTION, glossary),
        )
        // Flat caption lettering on a pale ground is classified ENCLOSED on device; the
        // structured shape, not the classifier, decides. Ordinary enclosed dialogue above
        // still returns null and stays with the engine.
        assertEquals(
            "بوبي مورس (المعروف باسم موكينغبيرد).",
            NameMemory.labelTranslation("BOBBI MORSE (A.K.A. MOCKINGBIRD).", RegionKind.ENCLOSED, glossary),
        )
        assertEquals(null, NameMemory.labelTranslation("Stay sharp, Bobbi.", RegionKind.ENCLOSED, glossary))
        // OCR variants seen on the device: dropped parentheses, dropped comma, dropped acronym dots.
        assertTrue(NameMemory.labelTranslation("BOBBI MORSE A.K.A. MOCKINGBIRD.", RegionKind.FREE, glossary)?.contains("بوبي مورس") == true)
        assertTrue(NameMemory.labelTranslation("JEMMA SIMMONS PHD.", RegionKind.FREE, glossary)?.startsWith("جيما سيمونز") == true)
        assertTrue(NameMemory.labelTranslation("SHIELD AGENT MELINDA MAY.", RegionKind.FREE, glossary)?.contains("شيلد") == true)
        // A glossary poisoned by an earlier bad Gemma label must not replay itself.
        val poisoned = mapOf(
            "S.H.I.E.L.D." to "ش.د.إ.ل.د، وكيلة شللودو",
            "JEMMA SIMMONS" to "جيما سيمونز، سيمونز",
            "BOBBI MORSE" to "موكينغبيرد",
            "MOCKINGBIRD" to "موكينغبيرد",
        )
        assertEquals(
            "وكيلة شيلد ميليندا ماي.",
            NameMemory.labelTranslation("S.H.I.E.L.D. AGENT MELINDA MAY.", RegionKind.ENCLOSED, poisoned, notes = "- MELINDA MAY: female, she/her"),
        )
        assertEquals("جيما سيمونز، دكتوراه في العلوم.", NameMemory.labelTranslation("JEMMA SIMMONS, PHD.", RegionKind.FREE, poisoned))
        // OCR spacing variants and the real notes format (Arabic name first, English in parens).
        assertEquals(
            "وكيلة شيلد ميليندا ماي.",
            NameMemory.labelTranslation(
                "S. H. I. E. L. D. AGENT: MELINDA MAY", RegionKind.ENCLOSED, glossary,
                notes = "- ميليندا ماي (MELINDA MAY): female, she/her",
            ),
        )
        assertTrue(NameMemory.labelTranslation("S H I E L D AGENT MELINDA MAY.", RegionKind.ENCLOSED, glossary)?.contains("شيلد") == true)
        assertTrue(NameMemory.labelTranslation("BOBBI MORSE (A. K. A. MOCKINGBIRD).", RegionKind.ENCLOSED, glossary)?.contains("بوبي مورس") == true)
        assertTrue(NameMemory.labelTranslation("JEMMA SIMMONS, PH.D.", RegionKind.ENCLOSED, glossary)?.startsWith("جيما سيمونز") == true)
        val enclosedLearned = NameMemory.detect(
            listOf(
                "BOBBI MORSE (A.K.A. MOCKINGBIRD)." to RegionKind.ENCLOSED,
                "JEMMA SIMMONS, PHD." to RegionKind.ENCLOSED,
                "S. H. I. E. L. D. AGENT MELINDA MAY." to RegionKind.ENCLOSED,
            ),
            emptyMap(),
        ).map { it.source }
        assertTrue("BOBBI MORSE" in enclosedLearned && "JEMMA SIMMONS" in enclosedLearned && "S.H.I.E.L.D." in enclosedLearned, enclosedLearned.toString())
        val bobbi = NameMemory.labelTranslation("BOBBI MORSE (A.K.A. MOCKINGBIRD).", RegionKind.FREE, poisoned)
        assertTrue(bobbi != null && bobbi.contains("موكينغبيرد") && bobbi != "موكينغبيرد (المعروف باسم موكينغبيرد).", bobbi.toString())
    }

    @Test
    fun arabicPunctuationInsideArabicTextOnly() {
        assertEquals("هل أنت متأكد؟", NameMemory.arabicPunctuation("هل أنت متأكد?"))
        assertEquals("وزارة الدفاع، هل تسمعني؟", NameMemory.arabicPunctuation("وزارة الدفاع, هل تسمعني ?"))
        assertEquals("S.H.I.E.L.D.", NameMemory.arabicPunctuation("S.H.I.E.L.D."))
        // Separated letters are joined even with no glossary entry, and via enforce when there is one.
        assertEquals("عميلة شيلد هنا", NameMemory.arabicPunctuation("عميلة ش ي ل د هنا"))
        assertEquals(
            "عميلة شيلد، ميليندا ماي",
            NameMemory.enforce(
                "S.H.I.E.L.D. AGENT MELINDA MAY.", "عميلة ش ي ل د، ميليندا ماي",
                mapOf("S.H.I.E.L.D." to "شيلد"),
            ),
        )
    }

    @Test
    fun promptsTellEveryEngineNamesAreNotMeanings() {
        val req = TranslateRequest(
            listOf(RegionItem(0, "p", RegionKind.CAPTION, "BATTLECARRIER PERICLES.")),
            Lang.EN, Lang.AR, mapOf("Mockingbird" to "موكينغبيرد"),
        )
        for (prompt in listOf(LlmContract.systemPrompt(req), LocalPrompt.system(req), LocalPrompt.plain(req.items[0], req).system)) {
            assertTrue(prompt.contains("names, not meanings"), prompt)
            assertTrue(prompt.contains("never translate what a name means") || prompt.contains("write by sound"), prompt)
            assertTrue(prompt.contains("spoken word", ignoreCase = true) || prompt.contains("word it is said as"), prompt)
            assertTrue(prompt.contains("Mockingbird"), prompt)
        }
        assertTrue(LlmContract.systemPrompt(req).contains("captions, labels", ignoreCase = true))
        assertTrue(LocalPrompt.system(req).contains("captions and labels too"))
    }
}
