package com.smnexstudio.panelglass.core.engine

import com.smnexstudio.panelglass.core.model.RegionKind

/**
 * A series' name memory for English-to-Arabic comics.
 *
 * The per-series glossary already existed, but nothing filled it: a character introduced in a caption
 * ("BOBBI MORSE (A.K.A. MOCKINGBIRD).") was re-decided by the model on every page, and codenames were
 * sometimes translated by meaning (Mockingbird as a bird) instead of kept as names. This object
 * detects the high-confidence name introductions comic lettering actually uses, renders each name in
 * Arabic script by sound once, and the pipeline saves it into the series glossary so every later page
 * is told the same spelling. Entries stay ordinary glossary rows: the reader can edit or delete them.
 *
 * Detection is deliberately narrow. Comic lettering is all-caps, so capitalisation says nothing;
 * only caption/label shapes and explicit introductions (A.K.A., Agent, Dr., …) count. Ordinary
 * sentences, and phrases built from common words ("DEPARTMENT OF DEFENSE"), are left to translation.
 */
object NameMemory {
    /** One detected name and the Arabic spelling it is remembered by. */
    data class Detected(val source: String, val target: String)

    /** Most names learned from one page; a cast list is long, a page of dialogue is not a cast list. */
    const val MAX_PER_PAGE = 16

    private val TITLES = setOf(
        "AGENT", "DR", "DOCTOR", "MR", "MRS", "MISS", "MS", "CAPTAIN", "COLONEL", "GENERAL",
        "SERGEANT", "OFFICER", "DETECTIVE", "PROFESSOR", "PRESIDENT", "SENATOR", "PRINCE",
        "PRINCESS", "KING", "QUEEN", "LORD", "LADY", "SIR", "MADAM",
    )

    /** Words that make a short caption a phrase to translate, not a name to remember. */
    private val COMMON = setOf(
        "THE", "AND", "OR", "OF", "TO", "IN", "ON", "AT", "FOR", "WITH", "FROM", "BUT", "NOT",
        "YOU", "YOUR", "HE", "SHE", "THEY", "WE", "IT", "IS", "ARE", "WAS", "WERE", "BE", "BEEN",
        "HAVE", "HAS", "HAD", "DO", "DOES", "DID", "WILL", "WOULD", "CAN", "COULD", "SHOULD",
        "MUST", "SHALL", "THIS", "THAT", "THERE", "HERE", "WHAT", "WHEN", "WHERE", "WHO", "WHY",
        "HOW", "ALL", "ANY", "NO", "YES", "NOW", "THEN", "LATER", "MEANWHILE", "ELSEWHERE",
        "DEPARTMENT", "DEFENSE", "DEFENCE", "MINISTRY", "BUREAU", "OFFICE", "HEADQUARTERS",
        "TEAM", "TEAMS", "GROUND", "ADVISED", "WARNING", "DANGER", "SECRET", "BASE", "CITY",
        "TOWN", "STREET", "ROAD", "BUILDING", "ROOM", "DOOR", "NIGHT", "DAY", "MORNING",
        "EVENING", "TODAY", "TOMORROW", "YESTERDAY", "YEAR", "YEARS", "TIME", "WAY", "THING",
        "THINGS", "MAN", "WOMAN", "BOY", "GIRL", "PEOPLE", "WORLD", "EARTH", "HOME", "HOUSE",
        "BACK", "OUT", "UP", "DOWN", "OVER", "UNDER", "AGAIN", "STILL", "JUST", "ONLY", "EVEN",
        "VERY", "TOO", "MUCH", "MANY", "MORE", "MOST", "OTHER", "ANOTHER", "SAME", "FIRST",
        "LAST", "NEW", "OLD", "GOOD", "BAD", "BIG", "SMALL", "LONG", "SHORT", "HIGH", "LOW",
    )

    private val TOKEN = Regex("""[A-Za-z]+(?:\.[A-Za-z]+)*\.?|[A-Za-z]+(?:['-][A-Za-z]+)*""")
    private val ACRONYM = Regex("""(?:[A-Za-z]\.){2,}""")

    /**
     * Names introduced by [items] (source text + kind, in reading order) that [existing] does not
     * already remember, in first-seen order, at most [MAX_PER_PAGE]. [existing] keys are compared
     * case-insensitively; a remembered name is never re-learned or overwritten.
     */
    fun detect(items: List<Pair<String, RegionKind>>, existing: Map<String, String>): List<Detected> {
        val known = existing.keys.map { it.trim().uppercase() }.toMutableSet()
        val out = ArrayList<Detected>()
        fun add(source: String) {
            val clean = source.trim().trim('.', ',', '(', ')').trim()
            if (clean.isEmpty() || out.size >= MAX_PER_PAGE) return
            // A dotted acronym is one name however the page punctuates it ("S.H.I.E.L.D.",
            // "S.H.I.E.L.D", "SHIELD"): remember it under one canonical spelling, rendered by
            // sound once, so later pages cannot re-decide it ("شيلدو" one page, "شيلد" the next).
            val acronym = acronymLetters(clean)
            val canonical = if (acronym != null) acronym.joinToString(".") + "." else clean
            if (!known.add(canonical.uppercase())) return
            if (acronym != null) known.add(acronym.joinToString("").uppercase())
            val target = if (acronym != null) transliterate(acronym.joinToString("")) else transliterate(clean)
            if (target.isNotBlank()) out += Detected(canonical, target)
        }
        for ((rawText, kind) in items) {
            if (kind == RegionKind.SFX) continue
            val text = normalizeOcrLabel(rawText)
            val tokens = TOKEN.findAll(text).map { it.value }.toList()
            if (tokens.isEmpty()) continue
            val upper = tokens.map { it.trimEnd('.').uppercase() }
            for ((i, tok) in upper.withIndex()) {
                when {
                    // "BOBBI MORSE (A.K.A. MOCKINGBIRD)." — the alias is a name, never a meaning.
                    tok == "A.K.A" || tok == "AKA" -> nameAfter(upper, i + 1)?.let(::add)
                    // "S.H.I.E.L.D. AGENT MELINDA MAY." / "DR. STRANGE" — title, then the name.
                    tok in TITLES -> nameAfter(upper, i + 1)?.let(::add)
                    // A dotted acronym is an organisation's name; keep it exactly, every page.
                    ACRONYM.matches(tokens[i]) -> add(tokens[i].trimEnd('.'))
                }
            }
            // Structured components are learned even when flat caption lettering was classified
            // ENCLOSED: the person before A.K.A./a credential is exactly what Gemma drops.
            Regex("""(?i)^(.+?)\s*\(?\s*A\.?K\.?A\.?\s+.+?\)?\.?$""").matchEntire(text.trim())
                ?.let { add(it.groupValues[1]) }
            Regex("""(?i)^(.+?),?\s+(?:PHD|MD|DDS)\.?$""").matchEntire(text.trim())
                ?.let { add(it.groupValues[1]) }
            // A short caption/free label of name-like words only: "LEO FITZ.", "BATTLECARRIER
            // PERICLES.", "STAMFORD, CONNECTICUT." A label holding a common word is a phrase.
            if (kind == RegionKind.CAPTION || kind == RegionKind.FREE || kind == RegionKind.IN_SCENE) {
                val words = upper.filter { it != "A.K.A" && it != "AKA" }
                val label = text.trim().trimEnd('.', ')').trim()
                val sentenceLike = label.any { it in "?!;:" } || label.contains("...")
                if (!sentenceLike && words.size in 1..4 && words.none { it in COMMON || it in TITLES } &&
                    words.all { it.length >= 2 || ACRONYM.matches(it) }
                ) {
                    // "(A.K.A. X)" was handled above; the label before it is the person's name.
                    // A trailing credential ("JEMMA SIMMONS, PHD.") is not part of the name.
                    val before = label.substringBefore('(').trim().trimEnd(',').trim()
                        .replace(Regex(""",?\s+(PHD|MD|DDS|ESQ|JR|SR|II|III|IV)$""", RegexOption.IGNORE_CASE), "")
                        .trim().trimEnd(',').trim()
                    if (before.isNotEmpty() && TOKEN.findAll(before).count() in 1..4) add(before)
                }
            }
        }
        return out
    }

    /** The 1–3 name tokens starting at [from], stopping at a common word, title or acronym. */
    private fun nameAfter(upper: List<String>, from: Int): String? {
        val parts = ArrayList<String>()
        for (i in from until minOf(upper.size, from + 3)) {
            val tok = upper[i]
            if (tok in COMMON || tok in TITLES || tok == "A.K.A" || tok == "AKA") break
            if (tok.length < 2 && !ACRONYM.matches(tok)) break
            parts += tok
            // A two-word personal name is the norm; a third word only for a short middle name.
            if (parts.size == 2 && (i + 1 >= upper.size || upper[i + 1].length > 1)) break
        }
        return parts.takeIf { it.isNotEmpty() }?.joinToString(" ")
    }


    /**
     * A structured English caption label translated without asking a small on-device model to
     * re-decide it. Gemma repeatedly expanded exactly these shapes (one S.H.I.E.L.D. mention became
     * the acronym plus an agency plus the agent twice; an A.K.A. caption lost the person's name;
     * a later label borrowed a name from context). When every component is a remembered name, an
     * acronym, an alias marker, a credential, or the word AGENT, the Arabic label is deterministic.
     * Anything sentence-like returns null and stays with the engine.
     */
    fun labelTranslation(source: String, kind: RegionKind, glossary: Map<String, String>, notes: String = ""): String? {
        if (kind == RegionKind.SFX) return null
        val text = normalizeOcrLabel(source)
        if (text.isEmpty() || text.any { it in "?!;" } || "..." in text) return null

        fun remembered(name: String): String? =
            glossary.entries.firstOrNull { it.key.trim().equals(name.trim(), ignoreCase = true) }
                ?.value?.trim()?.takeIf { it.isNotBlank() }

        fun repair(name: String, value: String): String {
            var out = value.trim().trimEnd('.', '،', ',').trim()
            val acronym = acronymLetters(name)
            if (acronym != null) {
                val spoken = transliterate(acronym.joinToString(""))
                out = correctAcronymSpokenForm(out, spoken)
                // A glossary row learned from a bad Gemma label can itself be the expansion
                // ("ش.د.إ.ل.د، وكيلة شللودو"). The acronym alone is the deterministic part.
                if (out != spoken && (out.contains(' ') || out.contains('،') || out.contains(','))) out = spoken
                return out
            }
            // Likewise, a remembered full name must not carry its surname twice.
            val words = out.split(Regex("\\s+"))
            if (words.size >= 3 && words.last().trim('،', ',') == words[words.size - 2].trim('،', ',')) {
                out = words.dropLast(1).joinToString(" ").trimEnd('،', ',')
            }
            return collapseDuplicatedRendering(name, name, out, out)
        }

        fun rendering(name: String): String? {
            val clean = name.trim().trim('.', ',', '(', ')').trim()
            if (!isNameLike(clean)) return null
            remembered(clean)?.let { return repair(clean, it) }
            val acronym = acronymLetters(clean)
            if (acronym != null) {
                val canonical = acronym.joinToString(".") + "."
                remembered(canonical)?.let { return repair(canonical, it) }
                remembered(acronym.joinToString(""))?.let { return repair(canonical, it) }
                return transliterate(acronym.joinToString(""))
            }
            // A remembered full label may carry its comma ("STAMFORD, CONNECTICUT"); otherwise
            // each comma-separated name keeps the remembered/transliterated spelling.
            return clean.split(',').joinToString("، ") { part ->
                val p = part.trim()
                remembered(p)?.let { repair(p, it) } ?: transliterate(p)
            }
        }

        Regex("""(?i)^(.+?)\s*\(?\s*A\.?K\.?A\.?\s+(.+?)\)?\.?$""").matchEntire(text)?.let { m ->
            var name = rendering(m.groupValues[1]) ?: return null
            val alias = rendering(m.groupValues[2]) ?: return null
            // A poisoned glossary row can remember the person by the alias alone
            // ("BOBBI MORSE" -> "موكينغبيرد"); then the label would say the alias twice and
            // lose the person, exactly as Gemma did. Recompute the person's own spelling.
            if (name == alias) name = transliterate(m.groupValues[1].trim().trim('.', ',', '(', ')'))
            return "$name (المعروف باسم $alias)."
        }
        Regex("""(?i)^(.+?),?\s+(PHD|MD|DDS)\.?$""").matchEntire(text)?.let { m ->
            val name = rendering(m.groupValues[1]) ?: return null
            val credential = when (m.groupValues[2].uppercase()) {
                "PHD" -> "دكتوراه في العلوم"
                "MD" -> "دكتوراه في الطب"
                else -> "دكتوراه في طب الأسنان"
            }
            return "$name، $credential."
        }
        Regex("""(?i)^((?:[A-Za-z]\.){2,}[A-Za-z]?\.?|[A-Z]{3,})[,\s]+AGENT[:\s]+(.+?)\.?$""").matchEntire(text)?.let { m ->
            val organisation = rendering(m.groupValues[1]) ?: return null
            val personName = m.groupValues[2].trim()
            val person = rendering(personName) ?: return null
            val female = Regex("""(?im)^\s*-\s*[^\n]*\b${Regex.escape(personName)}\b[^\n]*\bfemale\b""").containsMatchIn(notes)
            val male = Regex("""(?im)^\s*-\s*[^\n]*\b${Regex.escape(personName)}\b[^\n]*\bmale\b""").containsMatchIn(notes)
            return when {
                female -> "وكيلة $organisation $person."
                male -> "وكيل $organisation $person."
                else -> "$organisation: $person."
            }
        }
        Regex("""(?i)^AGENT[:\s]+(.+?)\.?$""").matchEntire(text)?.let { m ->
            val personName = m.groupValues[1].trim()
            val person = rendering(personName) ?: return null
            val female = Regex("""(?im)^\s*-\s*[^\n]*\b${Regex.escape(personName)}\b[^\n]*\bfemale\b""").containsMatchIn(notes)
            val male = Regex("""(?im)^\s*-\s*[^\n]*\b${Regex.escape(personName)}\b[^\n]*\bmale\b""").containsMatchIn(notes)
            return when {
                female -> "الوكيلة $person."
                male -> "الوكيل $person."
                else -> "$person."
            }
        }
        if (kind == RegionKind.ENCLOSED) return null
        val label = text.trimEnd('.').trim()
        if (!isNameLike(label)) return null
        return rendering(label)?.let { "$it." }
    }

    /**
     * OCR spacing variants of the same label: "S. H. I. E. L. D.", "S H I E L D AGENT",
     * "A. K. A.", "PH.D.". Collapsed before matching so one spacing choice cannot send a
     * structured label back to the model.
     */
    internal fun normalizeOcrLabel(source: String): String {
        var text = source.replace(Regex("\\s+"), " ").trim()
        text = text.replace(Regex("""(?i)\bA\.\s*K\.\s*A\.""") , "A.K.A.")
        text = text.replace(Regex("""(?i)\bP\.?H\.?D\.?\b"""), "PHD")
        text = text.replace(Regex("""\b(?:[A-Z]\.\s*){2,}[A-Z]\.?(?=\s|$)""")) { m ->
            m.value.filter { it.isLetter() }.toList().joinToString(".") + "."
        }
        text = text.replace(Regex("""\b(?:[A-Z]\s+){2,}[A-Z](?=\s+AGENT\b)""")) { m ->
            m.value.filter { it.isLetter() }.toList().joinToString(".") + "."
        }
        return text
    }

    private fun isNameLike(text: String): Boolean {
        val clean = text.trim().trim('.', ',', '(', ')').trim()
        if (clean.isEmpty() || clean.any { it in "?!;:()" } || "..." in clean) return false
        val tokens = TOKEN.findAll(clean).map { it.value }.toList()
        if (tokens.isEmpty() || tokens.size > 4) return false
        // Every character must belong to a token or label punctuation; a stray clause is not a label.
        if (clean.replace(TOKEN, "").any { !it.isWhitespace() && it !in ",.'-" }) return false
        val upper = tokens.map { it.trimEnd('.').uppercase() }
        return upper.none { it in COMMON || it in TITLES || it == "A.K.A" || it == "AKA" } &&
            tokens.all { it.trimEnd('.').length >= 2 || ACRONYM.matches(it) }
    }

    /**
     * [output] with every remembered name the model left in Latin script replaced by its remembered
     * Arabic spelling. A name the model rendered some other way (by meaning) cannot be located in
     * the output reliably, so it is left alone — the prompt rule is what prevents that; this pass
     * only guarantees the Latin form never survives next to Arabic lettering.
     */
    fun enforce(source: String, output: String, glossary: Map<String, String>): String {
        if (output.isBlank()) return output
        var out = TranslationQuality.stripInternalMarkers(output)
        // "(A.K.A. X)" is an alias introduction, not the noun phrase "الاسم المستعار" followed by X.
        if (Regex("""(?i)\bA\.?K\.?A\.?\b""").containsMatchIn(source)) {
            out = out.replace(Regex("""الاسم المستعار\s*[,،]\s*"""), "المعروف باسم ")
        }
        if (glossary.isEmpty()) return out
        val entries = glossary.entries.sortedByDescending { it.key.length }
        for ((term, rendering) in entries) {
            if (term.isBlank() || rendering.isBlank()) continue
            val words = term.trim().split(Regex("\\s+"))
            // The page may use only the surname ("…ON ME, MAY...") for a remembered full name.
            val mentioned = containsTerm(source, term) ||
                (words.size > 1 && words.last().length >= 3 && containsTerm(source, words.last()))
            if (!mentioned) continue
            // The exact remembered spelling already standing alone needs nothing; the same
            // spelling with stray Arabic letters glued on ("شيلدو" for "شيلد") is a near-miss
            // the model invented, and the remembered spelling replaces the whole token.
            out = joinSeparatedRendering(out, rendering)
            if (acronymLetters(term) != null) out = correctAcronymSpokenForm(out, rendering)
            out = correctArabicNearMiss(out, rendering)
            out = collapseDuplicatedRendering(source, term, out, rendering)
            if (acronymLetters(term) != null) {
                // "وكيلة شيلد، وكيلة ميليندا ماي": one AGENT in the source, said twice.
                out = out.replace(
                    Regex("""(وكيلة|وكيل)\s+""" + Regex.escape(rendering.trim()) + """\s*[,،]\s*\1\s+"""),
                    "$1 ${rendering.trim()} ",
                )
            }
            if (rendering in out) continue
            out = replaceTerm(out, term, rendering)
            // "Melinda May" remembered, but the model wrote only "May": the surname alone is the name.
            if (words.size > 1) {
                val last = words.last()
                if (last.length >= 3 && last.uppercase() !in COMMON) {
                    val part = rendering.trim().split(Regex("\\s+")).lastOrNull()
                    if (!part.isNullOrBlank() && part !in out) out = replaceTerm(out, last, part)
                }
            }
        }
        return out
    }

    /**
     * One source mention must not become the name twice in Arabic. The model expands a label
     * ("S.H.I.E.L.D. AGENT…" → "شيلد وكالة شيلد ووكيلة…"; "JEMMA SIMMONS, PHD." →
     * "جيما سيمونز، سيمونز، دكتوراه"), which is not an adjacent repeated word and slipped past
     * the earlier fix. Extra copies are removed deterministically; a source that mentions the
     * name twice keeps both.
     */
    private fun collapseDuplicatedRendering(source: String, term: String, output: String, rendering: String): String {
        var out = output
        val r = rendering.trim()
        if (r.isEmpty()) return out
        val allowed = maxOf(1, TranslationQuality.mentionCount(source, term))
        // Full name followed by its surname again: "جيما سيمونز، سيمونز، دكتوراه".
        val words = r.split(Regex("\\s+"))
        if (words.size > 1 && allowed == 1) {
            val surname = words.last()
            out = Regex(
                Regex.escape(r) + """\s*[,،]\s+""" + Regex.escape(surname) + """\s*[,،]?\s*"""
            ).replace(out, Regex.escapeReplacement("$r، "))
        }
        val letter = """[ء-يٮ-ۓ]"""
        val occurrence = Regex("""(?<!$letter)""" + Regex.escape(r) + """(?!$letter)""")
        while (occurrence.findAll(out).count() > allowed) {
            val matches = occurrence.findAll(out).toList()
            val first = matches.first()
            val afterFirst = out.substring(first.range.last + 1)
            // "شيلد وكالة شيلد …": the standalone copy before the organisation phrase is the expansion.
            val dropFirst = Regex("""^\s*[,،]?\s*(?:وكالة|هيئة|منظمة|منظمه|وكيلة|وكيل)\s+""" + Regex.escape(r) + """(?!$letter)""")
                .containsMatchIn(afterFirst)
            out = if (dropFirst) {
                out.removeRange(first.range.first, first.range.last + 1)
                    .replace(Regex("^\\s*[,،]\\s*"), "").replace(Regex("^\\s+"), "")
            } else {
                val last = matches.last()
                var start = last.range.first
                // Take a preceding comma/conjunction with the extra copy, not the kept text.
                val before = out.substring(0, start)
                val tail = Regex("""\s*[,،]\s*$|\s+و\s*$""").find(before)
                if (tail != null) start = tail.range.first
                out.removeRange(start, last.range.last + 1)
            }
            out = out.replace(Regex("\\s{2,}"), " ").replace(Regex("\\s+([،؟؛.!…:])"), "$1").trim()
        }
        return out
    }

    /** The letters of a dotted acronym ("S.H.I.E.L.D." → S,H,I,E,L,D), or null for anything else. */
    private fun acronymLetters(term: String): List<String>? {
        val t = term.trim()
        if (!Regex("""(?:[A-Za-z]\.){2,}[A-Za-z]?\.?""").matches(t)) return null
        return t.filter { it.isLetter() }.map { it.uppercase() }
    }

    /**
     * A pattern matching [term] as the page may write it: a dotted acronym with or without its
     * dots ("S.H.I.E.L.D.", "S.H.I.E.L.D", "SHIELD"), any other term literally.
     */
    private fun termPattern(term: String): String {
        val letters = acronymLetters(term)
        return if (letters != null) letters.joinToString("""\.?""") + """\.?"""
        else Regex.escape(term.trim())
    }

    private fun containsTerm(text: String, term: String): Boolean =
        Regex("""(?<![A-Za-z])""" + termPattern(term) + """(?![A-Za-z])""", RegexOption.IGNORE_CASE)
            .containsMatchIn(text)

    private fun replaceTerm(text: String, term: String, rendering: String): String =
        Regex("""(?<![A-Za-z])""" + termPattern(term) + """(?:'s)?(?![A-Za-z])""", RegexOption.IGNORE_CASE)
            .replace(text, Regex.escapeReplacement(rendering))

    /**
     * [rendering] with 1–2 stray Arabic letters glued to its end ("شيلدو") replaced by the exact
     * remembered spelling. A longer tail is a different word that merely starts alike, left alone.
     */
    private fun correctArabicNearMiss(text: String, rendering: String): String {
        val r = rendering.trim()
        if (r.isEmpty() || r.any { it.isWhitespace() }) return text
        // Arabic letters only: the block's punctuation (، ؟ ؛) after a name is not a stray letter.
        val letter = """[ء-يٮ-ۓ]"""
        return Regex("""(?<!$letter)""" + Regex.escape(r) + """$letter{1,2}(?!$letter)""")
            .replace(text, Regex.escapeReplacement(r))
    }


    /**
     * An acronym Gemma spelled by its letter names or by ear ("ش.د.إ.ل.د", "شللودو" for the
     * remembered "شيلد") is the same name, not a new one. TranslationEcho only rejects Latin
     * source left standing; it cannot see an Arabic spoken form. Compare consonant skeletons
     * (vowel letters dropped, doubles collapsed) and restore the remembered spelling.
     */
    private fun correctAcronymSpokenForm(text: String, rendering: String): String {
        val r = rendering.trim()
        if (r.isEmpty() || r.any { it.isWhitespace() }) return text
        fun skeleton(word: String): String {
            val consonants = word.filter { it in 'ء'..'ي' && it !in "اإآويىة" }
            return consonants.fold(StringBuilder()) { acc, c ->
                if (acc.isEmpty() || acc.last() != c) acc.append(c)
                acc
            }.toString()
        }
        val wanted = skeleton(r)
        if (wanted.length < 2) return text
        var out = Regex("""(?<![ء-ي])(?:[ء-ي][.·]\s*){2,}[ء-ي]\.?(?![ء-ي])""").replace(text) { m ->
            // Letter names arrive in acronym order (ش.د.إ.ل.د), not phonetic order (شيلد):
            // the same consonant set is the same acronym, however often a letter repeats.
            if (skeleton(m.value).toSet() == wanted.toSet()) r else m.value
        }
        out = Regex("""(?<![ء-ي])[ء-ي]{3,}(?![ء-ي])""").replace(out) { m ->
            when {
                m.value == r -> m.value
                // A glued conjunction is grammar, not part of the name: "وشيلد" stays "وشيلد".
                m.value[0] in "وف" && skeleton(m.value.drop(1)) == wanted -> m.value[0] + r
                skeleton(m.value) == wanted -> r
                else -> m.value
            }
        }
        return out
    }

    /** [rendering] lettered with spaces between its letters ("ش ي ل د") joined back to the remembered spelling. */
    private fun joinSeparatedRendering(text: String, rendering: String): String {
        val r = rendering.trim()
        if (r.length < 2 || r.any { it.isWhitespace() }) return text
        val separated = r.map { Regex.escape(it.toString()) }.joinToString("\\s+")
        return Regex(separated).replace(text, Regex.escapeReplacement(r))
    }

    /**
     * Arabic punctuation inside Arabic text: ؟ ، ؛ instead of ? , ;, and no space before closing
     * punctuation. Latin-only lines (a kept acronym, a sound effect) are untouched. A run of three or
     * more single Arabic letters separated by spaces is one word the model lettered apart ("ش ي ل د"
     * for "شيلد", seen on the page even with no glossary entry to enforce): Arabic has no one-letter
     * words to lose, so the run is joined deterministically instead of relying on a retry.
     */
    fun arabicPunctuation(text: String): String {
        if (text.none { it in '\u0600'..'\u06FF' }) return text
        val letter = "[\\u0621-\\u064A\\u066E-\\u06D3]"
        var out = Regex("(?<!$letter)($letter(?:\\s+$letter){2,})(?!$letter)")
            .replace(text) { it.value.replace(Regex("\\s+"), "") }
        out = out.replace('?', '؟').replace(';', '؛')
        out = Regex("""(?<=[؀-ۿ])\s*,\s*""").replace(out, "، ")
        out = Regex("""\s+([،؟؛.!…:])""").replace(out, "$1")
        return out.trim()
    }

    /**
     * An English name written in Arabic script by sound: Fitz → فيتز, Mockingbird → موكينغبيرد,
     * Coulson → كولسون. Rule-based and deliberately conservative — it only has to be one stable
     * spelling the reader can recognise and edit in the glossary, not a perfect pronunciation.
     */
    fun transliterate(name: String): String =
        name.trim().split(Regex("\\s+")).joinToString(" ") { word(it) }

    private fun word(raw: String): String {
        var w = raw.lowercase().filter { it.isLetter() || it == '-' || it == '\'' }
        if (w.isEmpty()) return raw
        if ('-' in w) return w.split('-').joinToString("-") { word(it) }
        w = w.replace("'", "")
        // A final s after a voiced sound is z (Simmons, Hayes); after a silent e it stays s (Morse).
        val voicedFinalS = w.endsWith('s') && w.length > 1 && w[w.length - 2] in "nmrlyaeiou"
        // Silent final e after a consonant (Morse): drop it, keep the rest.
        if (w.length > 3 && w.endsWith('e') && w[w.length - 2] !in "aeiou") w = w.dropLast(1)
        val out = StringBuilder()
        var i = 0
        while (i < w.length) {
            // A doubled consonant is one sound (Simmons, Bobbi, Battlecarrier).
            if (i > 0 && w[i] == w[i - 1] && w[i] !in "aeiou") { i++; continue }
            // A medial e in a closed syllable is barely heard (Battlecarrier, Connecticut); the
            // first syllable keeps it (Melinda, Pericles), and after a vowel sound it is silent (Hayes).
            if (w[i] == 'e' && i > 1 && w[i - 1] !in "aeiou" && (w.getOrNull(i + 1)?.let { it !in "aeiou" } == true)) { i++; continue }
            if (w[i] == 'e' && i > 0 && w[i - 1] == 'y') { i++; continue }
            val rest = w.substring(i)
            val (arabic, used) = when {
                rest.startsWith("tch") -> "تش" to 3
                rest.startsWith("sch") -> "ش" to 3
                rest.startsWith("igh") -> "اي" to 3
                rest.startsWith("ough") -> "و" to 4
                rest.startsWith("augh") -> "و" to 4
                rest.startsWith("tion") -> "شن" to 4
                rest.startsWith("sion") -> "جن" to 4
                rest.startsWith("ch") -> "تش" to 2
                rest.startsWith("sh") -> "ش" to 2
                rest.startsWith("ph") -> "ف" to 2
                rest.startsWith("th") -> "ث" to 2
                rest.startsWith("ck") -> "ك" to 2
                rest.startsWith("qu") -> "كو" to 2
                rest.startsWith("wh") -> "و" to 2
                rest.startsWith("wr") -> "ر" to 2
                rest.startsWith("kn") && i == 0 -> "ن" to 2
                rest.startsWith("gn") && i == 0 -> "ن" to 2
                rest.startsWith("ng") -> "نغ" to 2
                rest.startsWith("oo") -> "و" to 2
                rest.startsWith("ou") && rest.getOrNull(2) in listOf('l', 'r') -> "و" to 2
                rest.startsWith("ou") -> "او" to 2
                rest.startsWith("ow") -> "او" to 2
                rest.startsWith("ea") -> "ي" to 2
                rest.startsWith("ee") -> "ي" to 2
                rest.startsWith("ei") -> "ي" to 2
                rest.startsWith("ie") -> "ي" to 2
                rest.startsWith("ai") -> "اي" to 2
                rest.startsWith("ay") -> "اي" to 2
                rest.startsWith("ey") -> "ي" to 2
                rest.startsWith("oa") -> "و" to 2
                rest.startsWith("au") -> "و" to 2
                rest.startsWith("aw") -> "و" to 2
                rest.startsWith("eu") -> "يو" to 2
                rest.startsWith("ue") -> "و" to 2
                rest.startsWith("er") && i + 2 == w.length -> "ر" to 2
                w[i] == 's' && i == w.length - 1 && voicedFinalS -> "ز" to 1
                else -> single(w, i)
            }
            out.append(arabic)
            i += used
        }
        return out.toString()
    }

    /** One letter by sound, with the vowels a name needs to stay readable. */
    private fun single(w: String, i: Int): Pair<String, Int> {
        val c = w[i]
        val next = w.getOrNull(i + 1)
        return when (c) {
            'a' -> (if (i == 0) "ا" else "ا") to 1
            'b' -> "ب" to 1
            'c' -> (if (next in listOf('e', 'i', 'y')) "س" else "ك") to 1
            'd' -> "د" to 1
            'e' -> "ي" to 1
            'f' -> "ف" to 1
            'g' -> (if (next in listOf('e', 'i', 'y')) "ج" else "غ") to 1
            'h' -> "ه" to 1
            'i' -> "ي" to 1
            'j' -> "ج" to 1
            'k' -> "ك" to 1
            'l' -> "ل" to 1
            'm' -> "م" to 1
            'n' -> "ن" to 1
            'o' -> "و" to 1
            'p' -> "ب" to 1
            'q' -> "ك" to 1
            'r' -> "ر" to 1
            's' -> "س" to 1
            't' -> "ت" to 1
            'u' -> "و" to 1
            'v' -> "ف" to 1
            'w' -> "و" to 1
            'x' -> "كس" to 1
            'y' -> (if (i == w.length - 1) "ي" else "ي") to 1
            'z' -> "ز" to 1
            else -> "" to 1
        }
    }
}
