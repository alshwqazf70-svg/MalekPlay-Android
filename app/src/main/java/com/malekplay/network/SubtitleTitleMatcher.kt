package com.malekplay.network

import java.text.Normalizer
import java.util.Locale
import kotlin.math.abs
import kotlin.math.max
import kotlin.math.min

/** Confidence level distinguishing verified matches from probable candidates. */
enum class SubtitleMatchConfidence {
    CONFIRMED,
    POSSIBLE
}

data class TitleMatchEvaluation(
    val score: Int,
    val titleSimilarity: Int,
    val yearAdjustment: Int,
    val isAliasMatch: Boolean,
    val isExactOrStrongMatch: Boolean,
    val isAcceptableCandidate: Boolean,
    val hasSequelConflict: Boolean,
    val confidence: SubtitleMatchConfidence
)

/**
 * Flexible, multi-signal title, alias, transliteration, and year matcher for movie and TV searches.
 *
 * Design principles:
 * - Never rejects a candidate solely because release year is missing or differs.
 * - Supports punctuation, spacing, hyphenation, minor typos, word-order variations,
 *   abbreviations (`Pt` / `Part Two` / `II`), base-vs-subtitle (`Avatar: The Last Airbender` vs `Avatar`),
 *   alternate English names (`The Legend of Aang`), and Arabic titles/transliterations.
 * - Distinguishes confirmed matches from probable candidates without turning every partial prefix
 *   or sequel mismatch into an automatic confirmed match.
 */
object SubtitleTitleMatcher {

    const val MIN_ACCEPTABLE_SCORE = 45
    const val STRONG_MATCH_THRESHOLD = 82

    private val ARABIC_DIACRITICS = Regex("[\\u064B-\\u065F\\u0670\\u0640]")
    private val COMBINING_MARKS = Regex("\\p{Mn}+")
    private val ARABIC_SCRIPT = Regex("[\\u0600-\\u06FF]")
    private val LATIN_SCRIPT = Regex("[A-Za-z]")
    private val BRACKETED_YEAR = Regex("[(\\[](19\\d{2}|20\\d{2})[)\\]]")
    private val TRAILING_YEAR = Regex("^(.*\\S)\\s+(19\\d{2}|20\\d{2})$")
    private val COLON_OR_DASH_SPLIT = Regex("\\s*(?::|\\s[-–—]\\s)\\s*")
    private val APOSTROPHES = Regex("['’`ʼ]")
    private val NON_WORD_SPACES = Regex("[^\\p{L}\\p{N}]+")
    private val MULTI_SPACE = Regex("\\s+")
    private val ARABIC_MEDIA_PREFIX = Regex("^(?:مسلسل|فيلم|انمي|أنمي|برنامج|كرتون)\\s+")
    private val PART_WORD_NUMBER = Regex("\\bpart\\s+(one|two|three|four|five|six|seven|eight|nine|ten|i|ii|iii|iv|v|vi|vii|viii|ix|x)\\b")
    private val TRAILING_ROMAN = Regex("\\b(ii|iii|iv|vi|vii|viii|ix)\\b$")
    private val EXPLICIT_PART_NUMBER = Regex("\\b(?:part|pt|vol|volume|chapter)\\s*(\\d{1,2})\\b")
    private val STANDALONE_SEQUEL_NUMBER = Regex("\\b([2-9]|1[0-5])\\b")

    private val STOP_WORDS = setOf(
        "the", "a", "an", "of", "in", "on", "at", "to", "for", "by", "from",
        "ال", "في", "من", "على", "عن", "الى"
    )

    /**
     * Bidirectional alias groups connecting original, international, abbreviated, and Arabic titles.
     * The first Latin entry in each group is treated as the primary international search query.
     */
    private val ALIAS_GROUPS: List<List<String>> = listOf(
        listOf(
            "Avatar: The Last Airbender",
            "Avatar The Legend of Aang",
            "The Legend of Aang",
            "افاتار اسطوره انج",
            "افاتار المسخر الاخير",
            "افاتار اسطوره انغ",
            "افاتار"
        ),
        listOf("Avatar: The Legend of Korra", "The Legend of Korra", "اسطوره كورا", "افاتار اسطوره كورا"),
        listOf("La Casa de Papel", "Money Heist", "البروفيسور", "لاكاسا دي بابيل", "بيت الورق"),
        listOf("Attack on Titan", "Shingeki no Kyojin", "هجوم العمالقه"),
        listOf("Demon Slayer", "Kimetsu no Yaiba", "Demon Slayer: Kimetsu no Yaiba", "قاتل الشياطين"),
        listOf("Death Note", "مذكره الموت", "ديث نوت"),
        listOf("Detective Conan", "Case Closed", "المحقق كونان", "كونان"),
        listOf("One Piece", "ون بيس"),
        listOf("Naruto", "ناروتو"),
        listOf("Naruto Shippuden", "Naruto: Shippuden", "ناروتو شيبودن"),
        listOf("Dragon Ball Z", "دراغون بول زد", "دراغون بول"),
        listOf("Jujutsu Kaisen", "جوجوتسو كايسن"),
        listOf("Fullmetal Alchemist: Brotherhood", "Fullmetal Alchemist Brotherhood", "الكيميائي المعدني الكامل"),
        listOf("Hunter x Hunter", "القناص", "هنتر اكس هنتر"),
        listOf("Spirited Away", "Sen to Chihiro no Kamikakushi", "المخطوفه", "الرحله المخطوفه"),
        listOf("Breaking Bad", "بريكنج باد", "بريكنغ باد", "اختلال ضال"),
        listOf("Better Call Saul", "بيتر كول سول", "من الافضل الاتصال بسول"),
        listOf("Game of Thrones", "صراع العروش", "قيم اوف ثرونز"),
        listOf("House of the Dragon", "ال التنين", "بيت التنين", "هاوس اوف ذا دراغون"),
        listOf("The Lord of the Rings", "سيد الخواتم"),
        listOf("Harry Potter", "هاري بوتر"),
        listOf("Stranger Things", "اشياء غريبه", "سترينجر ثينغز"),
        listOf("Squid Game", "لعبه الحبار"),
        listOf("Dark", "دارك"),
        listOf("The Walking Dead", "الموتى السائرون", "ذا ووكنج ديد"),
        listOf("Prison Break", "بريزون بريك", "الهروب من السجن"),
        listOf("Peaky Blinders", "بيكي بلايندرز", "الاقنعه الهزيله"),
        listOf("Sherlock", "شيرلوك", "شرلوك"),
        listOf("Chernobyl", "تشيرنوبل", "تشرنوبل"),
        listOf("Friends", "فريندز", "الاصدقاء"),
        listOf("The Office", "المكتب", "ذا اوفيس"),
        listOf("The Sopranos", "ال سوبرانو", "ذا سوبرانوز"),
        listOf("Succession", "الخلافه", "سكسشن"),
        listOf("The Last of Us", "ذا لاست اوف اس", "اخرنا"),
        listOf("Severance", "سيفيرانس"),
        listOf("Black Mirror", "المرآه السوداء", "بلاك ميرور"),
        listOf("Vikings", "فايكنغز", "الفايكنج"),
        listOf("Mr. Robot", "Mr Robot", "مستر روبوت"),
        listOf("Interstellar", "انترستيلر", "بين النجوم"),
        listOf("Inception", "انسبشن", "استهلال"),
        listOf("The Dark Knight", "فارس الظلام"),
        listOf("The Batman", "ذا باتمان"),
        listOf("Batman", "باتمان"),
        listOf("Spider-Man", "Spiderman", "سبايدرمان", "سبايدر مان", "الرجل العنكبوت"),
        listOf("The Godfather", "العراب"),
        listOf("Oppenheimer", "اوبنهايمر"),
        listOf("Dune", "دون", "كثيب"),
        listOf("Dune: Part Two", "Dune Part 2", "دون الجزء الثاني", "كثيب الجزء الثاني", "دون 2"),
        listOf("Gladiator", "المصارع", "غلادياتور"),
        listOf("The Shawshank Redemption", "الخلاص من شاوشانك"),
        listOf("Pulp Fiction", "خيال رخيص"),
        listOf("Fight Club", "نادي القتال"),
        listOf("The Matrix", "ماتريكس", "المصفوفه")
    )

    private val NORMALIZED_ALIAS_GROUPS: List<Pair<List<String>, Set<String>>> by lazy {
        ALIAS_GROUPS.map { rawGroup ->
            val normalizedSet = rawGroup
                .flatMap { title -> normalizedForms(title) }
                .filter { it.isNotBlank() }
                .toSet()
            rawGroup to normalizedSet
        }
    }

    /** Normalizes Arabic orthography, digits, diacritics, abbreviations, and punctuation. */
    fun normalizeTitle(raw: String, stripTrailingYear: Boolean = true): String {
        if (raw.isBlank()) return ""
        var text = SubtitleQueryCleaner.normalizeDigits(raw).trim()

        // Strip bracketed year such as "The Batman (2022)" when non-empty text precedes it.
        val withoutBracketYear = BRACKETED_YEAR.replace(text, " ").trim()
        if (withoutBracketYear.isNotBlank()) {
            text = withoutBracketYear
        }

        // Normalize Arabic characters and diacritics.
        text = ARABIC_DIACRITICS.replace(text, "")
            .replace('أ', 'ا')
            .replace('إ', 'ا')
            .replace('آ', 'ا')
            .replace('ٱ', 'ا')
            .replace('ة', 'ه')
            .replace('ى', 'ي')
            .replace('ؤ', 'و')
            .replace('ئ', 'ي')

        // Strip Latin accents (e.g. Pokémon -> Pokemon, México -> Mexico).
        text = Normalizer.normalize(text, Normalizer.Form.NFD)
        text = COMBINING_MARKS.replace(text, "")

        text = text.lowercase(Locale.ROOT)
        text = APOSTROPHES.replace(text, "")
        text = text.replace("&", " and ")
        text = text
            .replace("الجزء الثاني", " part 2 ")
            .replace("الجزء الثالث", " part 3 ")
            .replace("الجزء الرابع", " part 4 ")
            .replace("الجزء الاول", " part 1 ")

        text = NON_WORD_SPACES.replace(text, " ").trim()
        text = MULTI_SPACE.replace(text, " ")
        val strippedMediaPrefix = ARABIC_MEDIA_PREFIX.replace(text, "").trim()
        if (strippedMediaPrefix.isNotBlank()) {
            text = strippedMediaPrefix
        }

        // Canonicalize common abbreviations & sequel numerals.
        val tokens = text.split(' ').filter { it.isNotBlank() }.map { token ->
            when (token) {
                "pt" -> "part"
                "vol" -> "volume"
                "ch" -> "chapter"
                "vs" -> "versus"
                "dr" -> "doctor"
                "mr" -> "mister"
                "st" -> "saint"
                else -> token
            }
        }
        text = tokens.joinToString(" ")

        text = PART_WORD_NUMBER.replace(text) { match ->
            "part ${wordOrRomanToInt(match.groupValues[1])}"
        }
        text = TRAILING_ROMAN.replace(text) { match ->
            wordOrRomanToInt(match.groupValues[1]).toString()
        }
        text = MULTI_SPACE.replace(text, " ").trim()

        if (stripTrailingYear) {
            val yearMatch = TRAILING_YEAR.matchEntire(text)
            if (yearMatch != null) {
                val candidateYear = yearMatch.groupValues[2].toIntOrNull()
                val leading = yearMatch.groupValues[1].trim()
                if (candidateYear != null && candidateYear in 1950..2035 && leading.isNotBlank()) {
                    text = leading
                }
            }
        }

        return text
    }

    /** Produces normalized variants (with and without trailing year) to preserve titles like 2049 / 1917. */
    private fun normalizedForms(raw: String): List<String> {
        val stripped = normalizeTitle(raw, stripTrailingYear = true)
        val kept = normalizeTitle(raw, stripTrailingYear = false)
        return listOf(stripped, kept).filter { it.isNotBlank() }.distinct()
    }

    /** Extracts the primary title before `:` or ` - ` if present. */
    fun extractBaseTitle(raw: String): String? {
        val cleaned = BRACKETED_YEAR.replace(raw, " ").trim()
        val parts = COLON_OR_DASH_SPLIT.split(cleaned, limit = 2)
        if (parts.size < 2) return null
        val base = parts[0].trim()
        return base.takeIf { normalizeTitle(it).length >= 2 }
    }

    /**
     * Expands a user or filename title into ordered search queries (original, international/Arabic
     * aliases, and base title before `:`), allowing English-only and international indexes to match.
     */
    fun expandSearchAliases(rawTitle: String): List<String> {
        val trimmed = rawTitle.trim()
        if (trimmed.isEmpty()) return emptyList()
        val queries = linkedSetOf<String>()
        queries += trimmed

        val forms = normalizedForms(trimmed).toSet()
        val baseNorm = extractBaseTitle(trimmed)?.let { normalizeTitle(it) }

        for ((rawGroup, normSet) in NORMALIZED_ALIAS_GROUPS) {
            if (forms.any { it in normSet }) {
                // Add top Latin and Arabic canonical forms from the matching alias group.
                rawGroup.filter { LATIN_SCRIPT.containsMatchIn(it) }.take(2).forEach { queries += it }
                rawGroup.filter { ARABIC_SCRIPT.containsMatchIn(it) }.take(1).forEach { queries += it }
            }
        }

        extractBaseTitle(trimmed)?.let { base ->
            if (base.length >= 3 && !base.equals(trimmed, ignoreCase = true)) {
                queries += base
            }
        }

        // If query is in Arabic script and not in static alias table, also check phonetic match against groups.
        if (ARABIC_SCRIPT.containsMatchIn(trimmed) && queries.none { LATIN_SCRIPT.containsMatchIn(it) }) {
            val querySkeleton = phoneticSkeleton(trimmed)
            if (querySkeleton.length >= 3) {
                for ((rawGroup, _) in NORMALIZED_ALIAS_GROUPS) {
                    val latinPrimary = rawGroup.firstOrNull { LATIN_SCRIPT.containsMatchIn(it) } ?: continue
                    val targetSkeleton = phoneticSkeleton(latinPrimary)
                    if (targetSkeleton == querySkeleton ||
                        (targetSkeleton.length >= 4 && editSimilarity(querySkeleton, targetSkeleton) >= 0.80)
                    ) {
                        queries += latinPrimary
                        break
                    }
                }
            }
        }

        if (baseNorm != null && queries.size < 5) {
            for ((rawGroup, normSet) in NORMALIZED_ALIAS_GROUPS) {
                if (baseNorm in normSet && rawGroup.first().contains(':')) {
                    queries += rawGroup.first()
                    break
                }
            }
        }

        return queries.take(5)
    }

    /**
     * Evaluates how well a provider candidate matches the requested title, optional year, and media type.
     */
    fun evaluate(
        queryTitle: String,
        candidateTitle: String,
        queryYear: Int? = null,
        candidateYear: Int? = null,
        requestedMediaType: String = "any",
        candidateMediaType: String? = null,
        alternateCandidateTitles: List<String> = emptyList(),
        allowProviderCrossScriptCandidate: Boolean = false
    ): TitleMatchEvaluation {
        val candidateNames = (listOf(candidateTitle) + alternateCandidateTitles)
            .map { it.trim() }
            .filter { it.isNotBlank() }
            .distinct()

        if (queryTitle.isBlank() || candidateNames.isEmpty()) {
            return rejectedEvaluation()
        }

        // Media type check: explicit movie vs explicit tv conflict lowers confidence / rejects strict mismatch.
        val normalizedCandidateType = candidateMediaType?.trim()?.lowercase(Locale.ROOT).orEmpty()
        val normalizedRequestedType = requestedMediaType.trim().lowercase(Locale.ROOT)
        val hasHardMediaTypeConflict = normalizedRequestedType in setOf("movie", "tv") &&
            normalizedCandidateType in setOf("movie", "tv") &&
            normalizedRequestedType != normalizedCandidateType

        var bestEval: TitleMatchEvaluation? = null
        for (candidate in candidateNames) {
            val single = evaluateSinglePair(
                queryTitle = queryTitle,
                candidateTitle = candidate,
                queryYear = queryYear,
                candidateYear = candidateYear,
                hasHardMediaTypeConflict = hasHardMediaTypeConflict,
                allowProviderCrossScriptCandidate = allowProviderCrossScriptCandidate
            )
            if (bestEval == null || single.score > bestEval.score) {
                bestEval = single
            }
        }

        return bestEval ?: rejectedEvaluation()
    }

    private fun evaluateSinglePair(
        queryTitle: String,
        candidateTitle: String,
        queryYear: Int?,
        candidateYear: Int?,
        hasHardMediaTypeConflict: Boolean,
        allowProviderCrossScriptCandidate: Boolean
    ): TitleMatchEvaluation {
        val queryForms = normalizedForms(queryTitle)
        val candidateForms = normalizedForms(candidateTitle)
        if (queryForms.isEmpty() || candidateForms.isEmpty()) return rejectedEvaluation()

        val primaryQuery = queryForms.first()
        val primaryCandidate = candidateForms.first()

        val querySequel = extractSequelNumber(primaryQuery)
        val candidateSequel = extractSequelNumber(primaryCandidate)
        val hasSequelConflict = (querySequel != null || candidateSequel != null) &&
            querySequel != candidateSequel

        var titleSimilarity = 0
        var isAliasMatch = false
        var isBaseOnlyMatch = false

        // 1. Exact normalized match (including compound-word equivalence like Spider-Man == Spiderman).
        val exactNormalized = queryForms.any { q ->
            candidateForms.any { c ->
                q == c || (q.replace(" ", "") == c.replace(" ", "") && q.replace(" ", "").length >= 3)
            }
        }
        if (exactNormalized && !hasSequelConflict) {
            titleSimilarity = 100
        }

        // 2. Known alias / alternate / Arabic title match.
        if (titleSimilarity < 92 && !hasSequelConflict) {
            val sharedAliasGroup = NORMALIZED_ALIAS_GROUPS.any { (_, groupSet) ->
                val qInGroup = queryForms.any { it in groupSet }
                val cInGroup = candidateForms.any { it in groupSet }
                qInGroup && cInGroup
            }
            if (sharedAliasGroup) {
                // Distinguish full alias equivalence ("The Legend of Aang" <-> "Avatar: The Last Airbender")
                // from short base name ("Avatar" <-> "Avatar: The Last Airbender").
                val qTokens = significantTokens(primaryQuery)
                val cTokens = significantTokens(primaryCandidate)
                val isShortVsExtendedSameWord = (qTokens.size == 1 && cTokens.size >= 2 && cTokens.containsAll(qTokens)) ||
                    (cTokens.size == 1 && qTokens.size >= 2 && qTokens.containsAll(cTokens))
                if (isShortVsExtendedSameWord) {
                    titleSimilarity = max(titleSimilarity, 72)
                    isBaseOnlyMatch = true
                } else {
                    titleSimilarity = max(titleSimilarity, 94)
                    isAliasMatch = true
                }
            }
        }

        // 3. Base-title before ':' or ' - ' comparison (e.g. "Avatar: The Last Airbender" vs "Avatar").
        val queryBase = extractBaseTitle(queryTitle)?.let { normalizeTitle(it) }
        val candidateBase = extractBaseTitle(candidateTitle)?.let { normalizeTitle(it) }
        if (titleSimilarity < 80 && !hasSequelConflict) {
            if ((queryBase != null && (queryBase == primaryCandidate || queryBase == candidateBase)) ||
                (candidateBase != null && candidateBase == primaryQuery)
            ) {
                val baseSim = if (queryBase != null && candidateBase != null && queryBase == candidateBase) 74 else 70
                if (baseSim > titleSimilarity) {
                    titleSimilarity = baseSim
                    isBaseOnlyMatch = true
                }
            }
        }

        // 4. Token overlap, word-order permutation, and typo edit-distance similarity.
        if (titleSimilarity < 90) {
            val tokenSim = computeTokenSimilarity(primaryQuery, primaryCandidate)
            val charSim = editSimilarity(
                primaryQuery.replace(" ", ""),
                primaryCandidate.replace(" ", "")
            )
            val combinedSim = when {
                !hasSequelConflict && tokenSim >= 0.95 && charSim >= 0.85 -> 93
                !hasSequelConflict && charSim >= 0.88 && min(primaryQuery.length, primaryCandidate.length) >= 4 -> 90
                !hasSequelConflict && tokenSim >= 0.80 -> 84
                !hasSequelConflict && charSim >= 0.80 && min(primaryQuery.length, primaryCandidate.length) >= 5 -> 78
                tokenSim >= 0.60 -> if (hasSequelConflict) 48 else 66
                tokenSim >= 0.45 && (primaryCandidate.startsWith("$primaryQuery ") || primaryQuery.startsWith("$primaryCandidate ")) ->
                    if (hasSequelConflict) 46 else 58
                else -> 0
            }
            titleSimilarity = max(titleSimilarity, combinedSim)
        }

        // 5. Phonetic transliteration & cross-script provider candidate fallback.
        val queryHasArabic = ARABIC_SCRIPT.containsMatchIn(queryTitle)
        val candidateHasArabic = ARABIC_SCRIPT.containsMatchIn(candidateTitle)
        val queryHasLatin = LATIN_SCRIPT.containsMatchIn(queryTitle)
        val candidateHasLatin = LATIN_SCRIPT.containsMatchIn(candidateTitle)
        val isCrossScript = (queryHasArabic && candidateHasLatin && !candidateHasArabic) ||
            (queryHasLatin && candidateHasArabic && !queryHasArabic)

        if (isCrossScript && titleSimilarity < 80 && !hasSequelConflict) {
            val qSkel = phoneticSkeleton(queryTitle)
            val cSkel = phoneticSkeleton(candidateTitle)
            if (qSkel.length >= 3 && cSkel.length >= 3) {
                val skelSim = editSimilarity(qSkel, cSkel)
                if (qSkel == cSkel || skelSim >= 0.82) {
                    titleSimilarity = max(titleSimilarity, 84)
                    isAliasMatch = true
                } else if (skelSim >= 0.68 || cSkel.startsWith(qSkel) || qSkel.startsWith(cSkel)) {
                    titleSimilarity = max(titleSimilarity, 68)
                }
            }
            if (allowProviderCrossScriptCandidate && titleSimilarity < 58) {
                titleSimilarity = 58
            }
        }

        if (hasSequelConflict && titleSimilarity > 48) {
            titleSimilarity = 48
        }

        // Year is strictly a secondary ranking signal — NEVER a mandatory gate or sole rejection cause!
        val yearAdjustment = when {
            queryYear == null || candidateYear == null -> 0
            queryYear == candidateYear -> 10
            abs(queryYear - candidateYear) == 1 -> 4
            else -> -5
        }

        val mediaTypePenalty = if (hasHardMediaTypeConflict) -35 else 0

        val finalScore = if (titleSimilarity == 0) {
            0
        } else {
            (titleSimilarity + yearAdjustment + mediaTypePenalty).coerceIn(1, 110)
        }

        val isExactOrStrong = !hasHardMediaTypeConflict &&
            !hasSequelConflict &&
            !isBaseOnlyMatch &&
            titleSimilarity >= STRONG_MATCH_THRESHOLD

        val isAcceptable = !hasHardMediaTypeConflict &&
            !hasSequelConflict &&
            titleSimilarity >= MIN_ACCEPTABLE_SCORE &&
            finalScore >= MIN_ACCEPTABLE_SCORE - 5

        val confidence = if (isExactOrStrong) {
            SubtitleMatchConfidence.CONFIRMED
        } else {
            SubtitleMatchConfidence.POSSIBLE
        }

        return TitleMatchEvaluation(
            score = finalScore,
            titleSimilarity = titleSimilarity,
            yearAdjustment = yearAdjustment,
            isAliasMatch = isAliasMatch,
            isExactOrStrongMatch = isExactOrStrong,
            isAcceptableCandidate = isAcceptable,
            hasSequelConflict = hasSequelConflict,
            confidence = confidence
        )
    }

    private fun significantTokens(normalized: String): List<String> {
        val rawTokens = normalized.split(' ').filter { it.isNotBlank() }
        val filtered = rawTokens.filter { token ->
            token !in STOP_WORDS && !(token.startsWith("ال") && token.length > 3 && token.removePrefix("ال") in STOP_WORDS)
        }.map { token ->
            if (ARABIC_SCRIPT.containsMatchIn(token) && token.startsWith("ال") && token.length >= 4) {
                token.removePrefix("ال")
            } else {
                token
            }
        }
        return filtered.ifEmpty { rawTokens }
    }

    private fun computeTokenSimilarity(a: String, b: String): Double {
        val tokensA = significantTokens(a)
        val tokensB = significantTokens(b)
        if (tokensA.isEmpty() || tokensB.isEmpty()) return 0.0

        // Match tokens allowing minor spelling difference or compound join.
        var matchedA = 0.0
        for (ta in tokensA) {
            val best = tokensB.maxOf { tb ->
                when {
                    ta == tb -> 1.0
                    min(ta.length, tb.length) >= 4 && editSimilarity(ta, tb) >= 0.82 -> 0.9
                    else -> 0.0
                }
            }
            matchedA += best
        }

        var matchedB = 0.0
        for (tb in tokensB) {
            val best = tokensA.maxOf { ta ->
                when {
                    tb == ta -> 1.0
                    min(ta.length, tb.length) >= 4 && editSimilarity(tb, ta) >= 0.82 -> 0.9
                    else -> 0.0
                }
            }
            matchedB += best
        }

        // Dice / F1 token overlap handles word-order differences cleanly while penalizing extra unrelated words.
        return (matchedA + matchedB) / (tokensA.size + tokensB.size).toDouble()
    }

    private fun extractSequelNumber(normalized: String): Int? {
        // Purely numeric titles like "1917", "300", "2012", "9" are movie titles, not sequel numbers.
        if (normalized.all { it.isDigit() }) return null
        EXPLICIT_PART_NUMBER.find(normalized)?.groupValues?.get(1)?.toIntOrNull()?.let { return it }
        val tokens = normalized.split(' ').filter { it.isNotBlank() }
        if (tokens.size >= 2) {
            val last = tokens.last()
            STANDALONE_SEQUEL_NUMBER.matchEntire(last)?.groupValues?.get(1)?.toIntOrNull()?.let { return it }
        }
        return null
    }

    private fun wordOrRomanToInt(token: String): Int = when (token.lowercase(Locale.ROOT)) {
        "one", "i" -> 1
        "two", "ii" -> 2
        "three", "iii" -> 3
        "four", "iv" -> 4
        "five", "v" -> 5
        "six", "vi" -> 6
        "seven", "vii" -> 7
        "eight", "viii" -> 8
        "nine", "ix" -> 9
        "ten", "x" -> 10
        else -> 1
    }

    /** Builds a rough consonant skeleton across Arabic and Latin scripts for transliterated loanwords. */
    internal fun phoneticSkeleton(raw: String): String {
        val norm = normalizeTitle(raw)
        val sb = StringBuilder()
        var i = 0
        while (i < norm.length) {
            if (i + 1 < norm.length) {
                val two = norm.substring(i, i + 2)
                when (two) {
                    "sh", "ch", "تش" -> {
                        sb.append('S')
                        i += 2
                        continue
                    }
                    "th" -> {
                        sb.append('T')
                        i += 2
                        continue
                    }
                    "ph" -> {
                        sb.append('f')
                        i += 2
                        continue
                    }
                    "gh" -> {
                        sb.append('g')
                        i += 2
                        continue
                    }
                    "kh" -> {
                        sb.append('k')
                        i += 2
                        continue
                    }
                }
            }
            when (val ch = norm[i]) {
                'b', 'p', 'ب', 'پ' -> sb.append('b')
                't', 'ت', 'ط', 'ث' -> sb.append('t')
                'd', 'د', 'ض', 'ذ' -> sb.append('d')
                'k', 'c', 'q', 'ك', 'ق' -> sb.append('k')
                'g', 'j', 'ج', 'غ', 'گ' -> sb.append('g')
                'f', 'v', 'ف', 'ڤ' -> sb.append('f')
                's', 'z', 'x', 'س', 'ص', 'ز', 'ظ' -> sb.append('s')
                'ش' -> sb.append('S')
                'خ', 'ح', 'ه', 'h' -> sb.append('h')
                'm', 'م' -> sb.append('m')
                'n', 'ن' -> sb.append('n')
                'l', 'ل' -> sb.append('l')
                'r', 'ر' -> sb.append('r')
                in '0'..'9' -> sb.append(ch)
            }
            i++
        }
        // Collapse consecutive identical consonants (e.g., "ppen" -> "bn").
        val rawSkel = sb.toString()
        val dedup = StringBuilder()
        for (ch in rawSkel) {
            if (dedup.isEmpty() || dedup.last() != ch) dedup.append(ch)
        }
        return dedup.toString()
    }

    internal fun editSimilarity(a: String, b: String): Double {
        if (a == b) return 1.0
        if (a.isEmpty() || b.isEmpty()) return 0.0
        val maxLen = max(a.length, b.length)
        if (maxLen > 80) {
            return if (a.contains(b) || b.contains(a)) {
                min(a.length, b.length).toDouble() / maxLen
            } else {
                0.0
            }
        }
        val prev = IntArray(b.length + 1) { it }
        val curr = IntArray(b.length + 1)
        for (i in 1..a.length) {
            curr[0] = i
            for (j in 1..b.length) {
                val cost = if (a[i - 1] == b[j - 1]) 0 else 1
                curr[j] = min(
                    min(curr[j - 1] + 1, prev[j] + 1),
                    prev[j - 1] + cost
                )
            }
            for (j in 0..b.length) prev[j] = curr[j]
        }
        val distance = prev[b.length]
        return (1.0 - distance.toDouble() / maxLen.toDouble()).coerceIn(0.0, 1.0)
    }

    private fun rejectedEvaluation(): TitleMatchEvaluation = TitleMatchEvaluation(
        score = 0,
        titleSimilarity = 0,
        yearAdjustment = 0,
        isAliasMatch = false,
        isExactOrStrongMatch = false,
        isAcceptableCandidate = false,
        hasSequelConflict = false,
        confidence = SubtitleMatchConfidence.POSSIBLE
    )
}
