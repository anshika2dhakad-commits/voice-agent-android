package com.voiceagent.app.brain

import java.util.Locale

/**
 * Detected primary language/script style of a voice command or spoken reply.
 */
enum class UserLanguage {
    ENGLISH,
    HINGLISH,
    HINDI
}

/**
 * Lightweight, zero-dependency normalizer for English, Hindi (Devanagari), and Hinglish
 * numbers, ordinals, language detection, and canonical intent normalization.
 */
object MultilingualNormalizer {

    private val DEVANAGARI_REGEX = Regex("[\\u0900-\\u097F]")
    private val DEVANAGARI_DIGIT_MAP = mapOf(
        '०' to '0', '१' to '1', '२' to '2', '३' to '3', '४' to '4',
        '५' to '5', '६' to '6', '७' to '7', '८' to '8', '९' to '9'
    )

    private val HINGLISH_HINT_TOKENS = setOf(
        "karo", "kholo", "bhejo", "bhej", "lagao", "padho", "dikhao", "hatao",
        "upar", "niche", "neeche", "wapas", "piche", "peeche", "ko", "ka", "ki",
        "se", "hai", "haan", "han", "hanji", "nahi", "nahin", "mat", "lekar",
        "aur", "par", "pe", "dabao", "baar", "lo", "sunao", "bacha", "bachi",
        "kitni", "kitna", "sabse", "agla", "pichla", "bada", "chhota",
        "chalu", "band", "rehne", "ruko", "thik", "theek", "ji", "jao", "paise"
    )

    private val CARDINAL_NUMBERS = mapOf(
        // English
        "one" to 1, "two" to 2, "three" to 3, "four" to 4, "five" to 5,
        "six" to 6, "seven" to 7, "eight" to 8, "nine" to 9, "ten" to 10,
        // Hinglish
        "ek" to 1, "do" to 2, "teen" to 3, "chaar" to 4, "char" to 4,
        "paanch" to 5, "panch" to 5, "chhe" to 6, "che" to 6, "saat" to 7,
        "aath" to 8, "nau" to 9, "das" to 10,
        // Hindi Devanagari
        "एक" to 1, "दो" to 2, "तीन" to 3, "चार" to 4,
        "पांच" to 5, "पाँच" to 5, "छह" to 6, "छे" to 6, "सात" to 7,
        "आठ" to 8, "नौ" to 9, "दस" to 10
    )

    private val ORDINAL_NUMBERS = mapOf(
        // English
        "first" to "1", "1st" to "1", "latest" to "1",
        "second" to "2", "2nd" to "2",
        "third" to "3", "3rd" to "3",
        "fourth" to "4", "4th" to "4",
        "fifth" to "5", "5th" to "5",
        "sixth" to "6", "6th" to "6",
        "seventh" to "7", "7th" to "7",
        "eighth" to "8", "8th" to "8",
        "ninth" to "9", "9th" to "9",
        "tenth" to "10", "10th" to "10",
        "last" to "last",
        // Hinglish
        "pehla" to "1", "pehli" to "1", "pehle" to "1",
        "doosra" to "2", "dusra" to "2", "doosri" to "2", "dusri" to "2",
        "teesra" to "3", "tisra" to "3", "teesri" to "3", "tisri" to "3",
        "chautha" to "4", "chauthi" to "4",
        "paanchva" to "5", "panchwa" to "5", "panchva" to "5", "paanchwa" to "5",
        "aakhiri" to "last", "aakhri" to "last", "akhiri" to "last",
        // Hindi Devanagari
        "पहला" to "1", "पहली" to "1", "पहले" to "1",
        "दूसरा" to "2", "दूसरी" to "2",
        "तीसरा" to "3", "तीसरी" to "3",
        "चौथा" to "4", "चौथी" to "4",
        "पांचवा" to "5", "पांचवां" to "5", "पाँचवा" to "5", "पाँचवां" to "5",
        "आखिरी" to "last", "आख़िरी" to "last"
    )

    private val ORDINAL_TO_ENGLISH_WORD = mapOf(
        "pehla" to "first", "pehli" to "first", "pehle" to "first",
        "पहला" to "first", "पहली" to "first", "पहले" to "first",
        "doosra" to "second", "dusra" to "second", "doosri" to "second", "dusri" to "second",
        "दूसरा" to "second", "दूसरी" to "second",
        "teesra" to "third", "tisra" to "third", "teesri" to "third", "tisri" to "third",
        "तीसरा" to "third", "तीसरी" to "third",
        "chautha" to "fourth", "chauthi" to "fourth",
        "चौथा" to "fourth", "चौथी" to "fourth",
        "paanchva" to "fifth", "panchwa" to "fifth", "panchva" to "fifth", "paanchwa" to "fifth",
        "पांचवा" to "fifth", "पांचवां" to "fifth", "पाँचवा" to "fifth", "पाँचवां" to "fifth",
        "aakhiri" to "last", "aakhri" to "last", "akhiri" to "last",
        "आखिरी" to "last", "आख़िरी" to "last"
    )

    private val WORD_TOKEN_SPLIT_REGEX = Regex("[\\s,\\.!?;:\"'₹।|/()\\[\\]{}]+")
    private val PUNCT_AND_SPACE_REGEX = Regex("\\s+")

    // Clause splitters preserving proper noun casing
    private val CLAUSE_CONNECTOR_SPLIT_REGEX = Regex(
        "\\s+(?:and\\s+then|and|then|aur|और|fir|phir|फिर)\\s+",
        RegexOption.IGNORE_CASE
    )
    private val CLAUSE_CONNECTOR_WORD_REGEX = Regex(
        "(?<=\\s)(?:aur|और|fir|phir|फिर)(?=\\s)",
        RegexOption.IGNORE_CASE
    )

    // Equivalent phrase replacements (case-preserving for non-matched words / proper nouns)
    private val PHRASE_EQUIVALENTS: List<Pair<Regex, String>> = listOf(
        Regex("(?<![\\p{L}\\p{Nd}])(?:open\\s+karo|chalu\\s+karo|kholo|खोलो)(?![\\p{L}\\p{Nd}])", RegexOption.IGNORE_CASE) to "open",
        Regex("(?<![\\p{L}\\p{Nd}])(?:send\\s+karo|bhej\\s+do|bhejo|भेज\\s+दो|भेजो)(?![\\p{L}\\p{Nd}])", RegexOption.IGNORE_CASE) to "send",
        Regex("(?<![\\p{L}\\p{Nd}])(?:share\\s+karo|शेयर\\s+करो)(?![\\p{L}\\p{Nd}])", RegexOption.IGNORE_CASE) to "share",
        Regex("(?<![\\p{L}\\p{Nd}])(?:scroll\\s+karo|स्क्रॉल\\s+करो)(?![\\p{L}\\p{Nd}])", RegexOption.IGNORE_CASE) to "scroll",
        Regex("(?<![\\p{L}\\p{Nd}])(?:click\\s+karo|dabao|दबाओ|क्लिक\\s+करो)(?![\\p{L}\\p{Nd}])", RegexOption.IGNORE_CASE) to "click"
    )

    // Post-canonicalization clause-level SOV -> SVO normalizations for cross-language SkillCache
    private val SOV_OPEN_APP_REGEX = Regex("^(.+?)\\s+open$", RegexOption.IGNORE_CASE)
    private val SOV_SEND_TWO_WORD_PROPER_RECIPIENT_REGEX = Regex(
        "^(.+?)\\s+([\\p{Lu}][^\\s]*\\s+[\\p{Lu}][^\\s]*)\\s+(?i:ko|को)\\s+(?i:(send|share))$"
    )
    private val SOV_SEND_WITH_RECIPIENT_REGEX = Regex(
        "^(.+)\\s+([^\\s]+)\\s+(?:ko|को)\\s+(send|share)$",
        RegexOption.IGNORE_CASE
    )
    private val SOV_DIRECT_SEND_RECIPIENT_REGEX = Regex(
        "^([^\\s]+(?:\\s+[^\\s]+)?)\\s+(?:ko|को)\\s+(send|share)$",
        RegexOption.IGNORE_CASE
    )
    private val SOV_SIMPLE_VERB_END_REGEX = Regex(
        "^(.+?)\\s+(search|find|click|scroll)\\s+(?:karo|करो)$",
        RegexOption.IGNORE_CASE
    )
    private val THIS_HINGLISH_REGEX = Regex(
        "(?<![\\p{L}\\p{Nd}])(?:इस|is(?=\\s+(?:photo|image|pic|file|chat|contact)\\b))(?![\\p{L}\\p{Nd}])",
        RegexOption.IGNORE_CASE
    )
    private val PHOTO_KO_PREFIX_REGEX = Regex("(?<![\\p{L}\\p{Nd}])(?:photo|फोटो)\\s+(?:ko|को)(?![\\p{L}\\p{Nd}])", RegexOption.IGNORE_CASE)
    private val DEVANAGARI_MEDIA_NOUNS: List<Pair<Regex, String>> = listOf(
        Regex("(?<![\\p{L}\\p{Nd}])फोटो(?![\\p{L}\\p{Nd}])") to "photo",
        Regex("(?<![\\p{L}\\p{Nd}])स्क्रीनशॉट(?![\\p{L}\\p{Nd}])") to "screenshot"
    )

    /**
     * Returns true when [text] contains any Devanagari Unicode character (`U+0900..U+097F`).
     */
    fun containsDevanagari(text: String): Boolean {
        return text.isNotEmpty() && DEVANAGARI_REGEX.containsMatchIn(text)
    }

    /**
     * Converts Devanagari digits (`०..९`) into ASCII digits (`0..9`).
     */
    fun normalizeDevanagariDigits(text: String): String {
        if (text.isEmpty()) return text
        var changed = false
        val sb = StringBuilder(text.length)
        for (ch in text) {
            val mapped = DEVANAGARI_DIGIT_MAP[ch]
            if (mapped != null) {
                sb.append(mapped)
                changed = true
            } else {
                sb.append(ch)
            }
        }
        return if (changed) sb.toString() else text
    }

    /**
     * Detects whether [text] is primarily Hindi (Devanagari), Hinglish, or English.
     */
    fun detectLanguage(text: String): UserLanguage {
        if (text.isBlank()) return UserLanguage.ENGLISH
        if (containsDevanagari(text)) {
            return UserLanguage.HINDI
        }
        val tokens = text.lowercase(Locale.ROOT)
            .split(WORD_TOKEN_SPLIT_REGEX)
            .filter { it.isNotEmpty() }
        if (tokens.any { it in HINGLISH_HINT_TOKENS }) {
            return UserLanguage.HINGLISH
        }
        return UserLanguage.ENGLISH
    }

    /**
     * Parses a cardinal count (`1..10`) across digits, English, Hinglish, and Devanagari words.
     */
    fun parseCardinalNumber(rawToken: String): Int? {
        val clean = normalizeDevanagariDigits(rawToken.trim()).lowercase(Locale.ROOT)
        if (clean.isEmpty()) return null
        CARDINAL_NUMBERS[clean]?.let { return it }
        return clean.toIntOrNull()
    }

    /**
     * Maps ordinal words (`pehla`, `दूसरा`, `1st`, `aakhiri`, etc.) or cardinals to `"1"`..`"10"` or `"last"`.
     */
    fun normalizeOrdinalToken(rawToken: String): String {
        val clean = normalizeDevanagariDigits(rawToken.trim()).lowercase(Locale.ROOT)
        ORDINAL_NUMBERS[clean]?.let { return it }
        CARDINAL_NUMBERS[clean]?.let { return it.toString() }
        return clean
    }

    /**
     * Converts a Hindi/Hinglish ordinal word into its canonical English word (`"first"`, `"second"`, ..., `"last"`),
     * or returns null if [token] is not a Hindi/Hinglish ordinal.
     */
    fun ordinalToEnglishWord(token: String): String? {
        val clean = normalizeDevanagariDigits(token.trim()).lowercase(Locale.ROOT)
        return ORDINAL_TO_ENGLISH_WORD[clean]
    }

    /**
     * Maps equivalent Hindi/Hinglish verbs/connectors/ordinals into canonical English tokens
     * while preserving proper nouns and contact names intact.
     */
    fun canonicalizeIntent(raw: String): String {
        val trimmed = normalizeDevanagariDigits(raw).trim()
        if (trimmed.isEmpty()) return ""

        // Split on clause connectors ("and", "then", "aur", "और") while preserving proper nouns
        val clauses = trimmed.split(CLAUSE_CONNECTOR_SPLIT_REGEX)
        val canonicalClauses = clauses.map { canonicalizeClause(it) }
        return canonicalClauses.joinToString(" and ")
            .replace(CLAUSE_CONNECTOR_WORD_REGEX, "and")
            .replace(PUNCT_AND_SPACE_REGEX, " ")
            .trim()
    }

    private fun canonicalizeClause(rawClause: String): String {
        var working = rawClause.trim()
        if (working.isEmpty()) return ""

        // Normalize Hindi/Hinglish ordinals to canonical English ordinal words without altering other words
        val tokens = working.split(Regex("\\s+")).map { token ->
            val stripped = token.trimEnd(',', '.', '!', '?', '।')
            val suffix = token.substring(stripped.length)
            val mapped = ordinalToEnglishWord(stripped)
            if (mapped != null) "$mapped$suffix" else token
        }
        working = tokens.joinToString(" ")

        // Replace Hindi/Hinglish equivalent phrases cleanly
        for ((regex, replacement) in DEVANAGARI_MEDIA_NOUNS) {
            working = regex.replace(working, replacement)
        }
        for ((regex, replacement) in PHRASE_EQUIVALENTS) {
            working = regex.replace(working, replacement)
        }
        if (detectLanguage(rawClause) != UserLanguage.ENGLISH) {
            working = THIS_HINGLISH_REGEX.replace(working, "this")
        }
        working = PHOTO_KO_PREFIX_REGEX.replace(working, "photo")
        working = working.replace(PUNCT_AND_SPACE_REGEX, " ").trim()

        // Canonicalize common SOV Hinglish clause shapes -> English SVO shape for cross-language SkillCache
        SOV_OPEN_APP_REGEX.matchEntire(working)?.let { match ->
            val app = match.groupValues[1].trim()
            if (app.isNotEmpty()) {
                return "open $app"
            }
        }
        (SOV_SEND_TWO_WORD_PROPER_RECIPIENT_REGEX.matchEntire(working)
            ?: SOV_SEND_WITH_RECIPIENT_REGEX.matchEntire(working))?.let { match ->
            val obj = match.groupValues[1].trim()
            val recipient = match.groupValues[2].trim()
            val verb = match.groupValues[3].lowercase(Locale.ROOT)
            if (obj.isNotEmpty() && recipient.isNotEmpty()) {
                return "$verb $obj to $recipient"
            }
        }
        SOV_DIRECT_SEND_RECIPIENT_REGEX.matchEntire(working)?.let { match ->
            val recipient = match.groupValues[1].trim()
            val verb = match.groupValues[2].lowercase(Locale.ROOT)
            if (recipient.isNotEmpty()) {
                return "$verb to $recipient"
            }
        }
        SOV_SIMPLE_VERB_END_REGEX.matchEntire(working)?.let { match ->
            val arg = match.groupValues[1].trim()
            val verb = match.groupValues[2].lowercase(Locale.ROOT)
            if (arg.isNotEmpty()) {
                return "$verb $arg"
            }
        }
        return working
    }
}
