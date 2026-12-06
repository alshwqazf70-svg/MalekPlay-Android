package com.malekplay.network

import java.text.Normalizer
import java.util.Locale
import kotlin.math.abs
import kotlin.math.max
import kotlin.math.min

enum class SubtitleMatchConfidence {
    CONFIRMED,
    PROBABLE
}

data class SubtitleTitleMatchResult(
    val score: Int,
    val confidence: SubtitleMatchConfidence?,
    val isAliasMatch: Boolean = false,
    val isPrefixOrPartialMatch: Boolean = false,
    val reasonCode: String = "NONE"
) {
    val accepted: Boolean
        get() = confidence != null && score >= MIN_PROBABLE_TITLE_SCORE

    companion object {
        const val MIN_CONFIRMED_TITLE_SCORE = 82
        const val MIN_PROBABLE_TITLE_SCORE = 58
    }
}

data class ExtractedEpisodeMarker(
    val season: Int?,
    val episode: Int?,
    val endEpisode: Int? = null,
    val isExplicitMultiEpisode: Boolean = false,
    val isSeasonPack: Boolean = false
)

object SubtitleTitleMatcher {

    private val englishArticles = setOf("the", "a", "an")

    private val wordSequelNumbers = mapOf(
        "one" to "1", "first" to "1", "i" to "1",
        "two" to "2", "second" to "2", "ii" to "2",
        "three" to "3", "third" to "3", "iii" to "3",
        "four" to "4", "fourth" to "4", "iv" to "4",
        "five" to "5", "fifth" to "5", "v" to "5",
        "six" to "6", "sixth" to "6", "vi" to "6",
        "seven" to "7", "seventh" to "7", "vii" to "7",
        "eight" to "8", "eighth" to "8", "viii" to "8",
        "nine" to "9", "ninth" to "9", "ix" to "9",
        "ten" to "10", "tenth" to "10", "x" to "10"
    )

    private val arabicOrdinalSeasons = mapOf(
        "الاول" to 1, "الأول" to 1, "اول" to 1,
        "الثاني" to 2, "ثاني" to 2,
        "الثالث" to 3, "ثالث" to 3,
        "الرابع" to 4, "رابع" to 4,
        "الخامس" to 5, "خامس" to 5,
        "السادس" to 6, "سادس" to 6,
        "السابع" to 7, "سابع" to 7,
        "الثامن" to 8, "ثامن" to 8,
        "التاسع" to 9, "تاسع" to 9,
        "العاشر" to 10, "عاشر" to 10
    )

    private val canonicalAliasGroups: List<Set<String>> by lazy {
        listOf(
        setOf(
            "avatar the last airbender",
            "avatar the legend of aang",
            "the legend of aang",
            "the last airbender",
            "atla",
            "افاتار اسطوره انج",
            "افاتار مسخر الهواء الاخير"
        ),
        setOf("the legend of korra", "avatar the legend of korra", "اسطوره كورا"),
        setOf("la casa de papel", "money heist", "البروفيسور", "لا كاسا دي بابيل"),
        setOf("attack on titan", "shingeki no kyojin", "aot", "هجوم العمالقه"),
        setOf("demon slayer", "kimetsu no yaiba", "demon slayer kimetsu no yaiba", "قاتل الشياطين"),
        setOf("jujutsu kaisen", "جوجوتسو كايسن"),
        setOf("death note", "مذكره الموت", "ديث نوت"),
        setOf("fullmetal alchemist brotherhood", "hagane no renkinjutsushi", "الخيميائي المعدني الكامل"),
        setOf("my hero academia", "boku no hero academia", "اكاديميه بطلي"),
        setOf("hunter x hunter", "القناص", "هنتر اكس هنتر"),
        setOf("one piece", "ون بيس"),
        setOf("naruto shippuden", "ناروتو شيبودن"),
        setOf("solo leveling", "ore dake level up na ken", "سولو ليفلينج"),
        setOf("game of thrones", "صراع العروش"),
        setOf("house of the dragon", "ال التنين", "بيت التنين"),
        setOf("the lord of the rings the rings of power", "the rings of power", "خواتم السلطه"),
        setOf("breaking bad", "بريكنج باد", "اختلال ضال"),
        setOf("better call saul", "من الافضل الاتصال بسول", "بيتر كول سول"),
        setOf("prison break", "الهروب من السجن", "بريزون بريك"),
        setOf("stranger things", "اشياء غريبه", "سترينجر ثينغز"),
        setOf("peaky blinders", "بيكي بلايندرز"),
        setOf("squid game", "ojingeo geim", "لعبه الحبار"),
        setOf("the walking dead", "الموتي السائرون"),
        setOf("chernobyl", "تشيرنوبل"),
        setOf("interstellar", "بين النجوم", "انترستيلر"),
        setOf("inception", "استهلال", "انسبشن"),
        setOf("the dark knight", "فارس الظلام"),
        setOf("the godfather", "العراب"),
        setOf("spirited away", "sen to chihiro no kamikakushi", "المخطوفه")
        ).map { group -> group.mapTo(LinkedHashSet()) { normalizeTitle(it) } }
    }

    private val trailingYearRegex = Regex("""^(.*\S)\s+\(?((?:19|20)\d{2})\)?$""")
    private val sequelMarkerRegex = Regex(
        """\b(?:part|chapter|vol|volume|book)\s+(\d+|i|ii|iii|iv|v|vi|vii|viii|ix|x|one|two|three|four|five|six|seven|eight|nine|ten)\b""",
        RegexOption.IGNORE_CASE
    )
    private val trailingSequelNumberRegex = Regex("""^(.*\p{L}{2,})\s+([2-9]|10|ii|iii|iv|v)$""")

    private val multiSxxExxRegex = Regex(
        """(?i)(?<![A-Za-z0-9])s(\d{1,2})[\s._-]*e(\d{1,3})(?:[\s._-]*(?:e|-|to)[\s._-]*e?(\d{1,3}))?(?![A-Za-z0-9])"""
    )
    private val nxnnRegex = Regex(
        """(?i)(?<![A-Za-z0-9])(\d{1,2})x(\d{1,3})(?:\s*-\s*(\d{1,3}))?(?![A-Za-z0-9])"""
    )
    private val seasonEpisodeWordsRegex = Regex(
        """(?i)\bseason[\s._-]*(\d{1,2})[\s._-]*(?:episode|ep|e)[\s._-]*(\d{1,3})\b"""
    )
    private val arabicSeasonEpisodeRegex = Regex(
        """(?:الموسم|موسم)\s*(\d{1,2}|الاول|الأول|اول|الثاني|ثاني|الثالث|ثالث|الرابع|رابع|الخامس|خامس|السادس|سادس|السابع|سابع|الثامن|ثامن|التاسع|تاسع|العاشر|عاشر)[\s._،-]*(?:الحلقة|الحلقه|حلقة|حلقه|ح)\s*(\d{1,3})"""
    )
    private val standaloneEpisodeRegex = Regex(
        """(?i)(?:(?<![A-Za-z0-9])(?:episode|ep)[\s._-]*(\d{1,3})|(?:الحلقة|الحلقه|حلقة|حلقه)\s*(\d{1,3})|(?<![A-Za-z0-9])e(\d{2,3}))(?![A-Za-z0-9])"""
    )
    private val seasonOnlyRegex = Regex(
        """(?i)(?:\bseason[\s._-]*(\d{1,2})\b|(?<![A-Za-z0-9])s(\d{1,2})(?![A-Za-z0-9eE\d])|(?:الموسم|موسم)\s*(\d{1,2}|الاول|الأول|اول|الثاني|ثاني|الثالث|ثالث|الرابع|رابع|الخامس|خامس))"""
    )
    private val seasonPackPhraseRegex = Regex(
        """(?i)\b(?:complete\s+season|full\s+season|season\s+pack|all\s+episodes|complete\s+series)\b|(?:الموسم\s+كامل|كامل\s+الحلقات|جميع\s+الحلقات)"""
    )

    fun normalizeDigits(value: String): String {
        if (value.isEmpty()) return value
        val sb = StringBuilder(value.length)
        for (ch in value) {
            when (ch) {
                in '\u0660'..'\u0669' -> sb.append(('0'.code + (ch.code - '\u0660'.code)).toChar())
                in '\u06F0'..'\u06F9' -> sb.append(('0'.code + (ch.code - '\u06F0'.code)).toChar())
                else -> sb.append(ch)
            }
        }
        return sb.toString()
    }

    fun normalizeTitle(value: String, stripTrailingYear: Boolean = false): String {
        if (value.isBlank()) return ""
        var text = normalizeDigits(value)
            .replace('\u0640', ' ') // Arabic tatweel
            .replace('أ', 'ا')
            .replace('إ', 'ا')
            .replace('آ', 'ا')
            .replace('ٱ', 'ا')
            .replace('ة', 'ه')
            .replace('ى', 'ي')
            .replace('ؤ', 'و')
            .replace('ئ', 'ي')

        text = Normalizer.normalize(text, Normalizer.Form.NFD)
            .replace(Regex("""\p{Mn}+"""), "")
            .lowercase(Locale.ROOT)
            .replace("&", " and ")
            .replace(Regex("""['’`´]"""), "")
            .replace(Regex("""[^\p{L}\p{N}]+"""), " ")
            .trim()
            .replace(Regex("""\s+"""), " ")

        if (text.isEmpty()) return ""

        // Canonicalize sequel words: "part two" / "part ii" -> "part 2"
        text = sequelMarkerRegex.replace(text) { match ->
            val rawNum = match.groupValues[1].lowercase(Locale.ROOT)
            val canonicalNum = wordSequelNumbers[rawNum] ?: rawNum
            "part $canonicalNum"
        }

        // Canonicalize trailing Roman numerals II..X after a multi-letter word ("rocky ii" -> "rocky 2")
        val trailingRoman = Regex("""^(.*\p{L}{2,})\s+(ii|iii|iv|v|vi|vii|viii|ix|x)$""").matchEntire(text)
        if (trailingRoman != null) {
            val mapped = wordSequelNumbers[trailingRoman.groupValues[2]]
            if (mapped != null) {
                text = "${trailingRoman.groupValues[1]} $mapped"
            }
        }

        if (stripTrailingYear) {
            val yearMatch = trailingYearRegex.matchEntire(text)
            if (yearMatch != null) {
                val prefix = yearMatch.groupValues[1].trim()
                val yearVal = yearMatch.groupValues[2].toIntOrNull()
                if (prefix.isNotEmpty() && yearVal != null && yearVal in 1920..2035 && prefix != "blade runner") {
                    text = prefix
                }
            }
        }

        return text.replace(Regex("""\s+"""), " ").trim()
    }

    fun stripArticles(normalizedTitle: String): String {
        val tokens = normalizedTitle.split(' ').filter { it.isNotBlank() }
        val filtered = tokens.filterNot { it in englishArticles }
        return if (filtered.isEmpty()) normalizedTitle else filtered.joinToString(" ")
    }

    /**
     * Expands a user or filename title into prioritized search query candidates
     * (including known bilingual/original aliases and colon-separated main title fallback).
     */
    fun expandSearchQueries(
        title: String,
        extraAliases: Collection<String> = emptyList(),
        maxQueries: Int = 4
    ): List<String> {
        val primary = title.trim()
        if (primary.isEmpty()) return emptyList()

        val ordered = LinkedHashMap<String, String>()
        fun addCandidate(raw: String) {
            val cleaned = raw.trim().replace(Regex("""\s+"""), " ")
            if (cleaned.length < 2) return
            val key = normalizeTitle(cleaned)
            if (key.isNotEmpty() && key !in ordered) {
                ordered[key] = cleaned
            }
        }

        addCandidate(primary)
        extraAliases.forEach(::addCandidate)

        // Add punctuation-free form if primary had colons/hyphens
        val colonSplit = primary.split(Regex("""\s*[:–—-]\s*""")).map { it.trim() }.filter { it.length >= 2 }
        val dePunctuated = primary.replace(Regex("""[:–—-]+"""), " ").replace(Regex("""\s+"""), " ").trim()
        addCandidate(dePunctuated)

        // Known alias lookup (e.g., Arabic title -> English canonical title, Legend of Aang -> Last Airbender)
        val normPrimary = normalizeTitle(primary, stripTrailingYear = true)
        val normNoArticles = stripArticles(normPrimary)
        for (group in canonicalAliasGroups) {
            if (normPrimary in group || normNoArticles in group.map(::stripArticles)) {
                // Prefer Latin canonical aliases for international providers, plus primary
                group.sortedByDescending { alias ->
                    val isLatin = alias.any { it in 'a'..'z' }
                    (if (isLatin) 100 else 0) + alias.length
                }.forEach(::addCandidate)
            }
        }

        // Subtitle / prefix parts of colon-separated titles (e.g. "Avatar: The Last Airbender" -> "The Last Airbender", "Avatar")
        if (colonSplit.size >= 2) {
            val subtitlePart = colonSplit.drop(1).joinToString(" ")
            if (subtitlePart.split(' ').size >= 2) {
                addCandidate(subtitlePart)
            }
            val mainPrefix = colonSplit.first()
            if (mainPrefix.length >= 3) {
                addCandidate(mainPrefix)
            }
        }

        return ordered.values.take(maxQueries)
    }

    /**
     * Evaluates flexible similarity between a requested title (plus optional aliases)
     * and one or more candidate titles from a subtitle provider.
     */
    fun matchTitle(
        queryTitle: String,
        candidateTitles: Collection<String>,
        queryAliases: Collection<String> = emptyList()
    ): SubtitleTitleMatchResult {
        val allQueries = buildList {
            add(queryTitle)
            addAll(queryAliases)
        }.map { it.trim() }.filter { it.isNotEmpty() }

        if (allQueries.isEmpty()) {
            return SubtitleTitleMatchResult(0, null, reasonCode = "EMPTY_QUERY")
        }

        var best = SubtitleTitleMatchResult(0, null, reasonCode = "NO_CANDIDATES")
        for (q in allQueries) {
            val isSecondaryAlias = !q.equals(queryTitle.trim(), ignoreCase = true)
            for (cand in candidateTitles) {
                if (cand.isBlank()) continue
                val current = matchSinglePair(q, cand, isSecondaryAlias)
                if (current.score > best.score) {
                    best = current
                }
            }
        }
        return best
    }

    private fun matchSinglePair(
        rawQuery: String,
        rawCandidate: String,
        viaInputAlias: Boolean
    ): SubtitleTitleMatchResult {
        val qNormFull = normalizeTitle(rawQuery, stripTrailingYear = false)
        val cNormFull = normalizeTitle(rawCandidate, stripTrailingYear = false)
        val qNorm = normalizeTitle(rawQuery, stripTrailingYear = true)
        val cNorm = normalizeTitle(rawCandidate, stripTrailingYear = true)

        if (qNorm.isEmpty() || cNorm.isEmpty()) {
            return SubtitleTitleMatchResult(0, null, reasonCode = "EMPTY_NORMALIZED")
        }

        // Guardrail: explicit sequel conflict ("Dune" vs "Dune: Part Two", "Toy Story" vs "Toy Story 3")
        if (hasConflictingSequelNumber(qNorm, cNorm)) {
            return SubtitleTitleMatchResult(
                score = 25,
                confidence = null,
                reasonCode = "SEQUEL_MISMATCH"
            )
        }

        if (qNormFull == cNormFull || qNorm == cNorm) {
            val score = if (viaInputAlias) 95 else 100
            return SubtitleTitleMatchResult(
                score = score,
                confidence = SubtitleMatchConfidence.CONFIRMED,
                isAliasMatch = viaInputAlias,
                reasonCode = if (viaInputAlias) "EXACT_ALIAS" else "EXACT_NORMALIZED"
            )
        }

        val qCore = stripArticles(qNorm)
        val cCore = stripArticles(cNorm)
        if (qCore.isNotEmpty() && qCore == cCore) {
            return SubtitleTitleMatchResult(
                score = if (viaInputAlias) 94 else 97,
                confidence = SubtitleMatchConfidence.CONFIRMED,
                isAliasMatch = viaInputAlias,
                reasonCode = "EXACT_CORE"
            )
        }

        // Known canonical alias group check
        if (areKnownAliases(qNorm, cNorm, qCore, cCore)) {
            return SubtitleTitleMatchResult(
                score = 94,
                confidence = SubtitleMatchConfidence.CONFIRMED,
                isAliasMatch = true,
                reasonCode = "KNOWN_ALIAS_GROUP"
            )
        }

        val qTokens = qCore.split(' ').filter { it.isNotBlank() }
        val cTokens = cCore.split(' ').filter { it.isNotBlank() }
        val qSet = qTokens.toSet()
        val cSet = cTokens.toSet()

        // Same word set in a different word order
        if (qSet.isNotEmpty() && qSet == cSet) {
            return SubtitleTitleMatchResult(
                score = 91,
                confidence = SubtitleMatchConfidence.CONFIRMED,
                isAliasMatch = viaInputAlias,
                reasonCode = "REORDERED_TOKENS"
            )
        }

        // Colon / hyphen prefix or subtitle relationship (e.g. "Avatar: The Last Airbender" vs "Avatar" or "The Last Airbender")
        val qParts = splitTitleSegments(rawQuery)
        val cParts = splitTitleSegments(rawCandidate)
        val segmentScore = scoreSegmentRelationship(qCore, cCore, qParts, cParts)
        if (segmentScore != null) {
            return segmentScore
        }

        // Token overlap (Dice & containment) + character similarity for typos/abbreviations
        val intersectionCount = countFuzzyTokenMatches(qTokens, cTokens)
        val tokenDice = if (qTokens.isEmpty() || cTokens.isEmpty()) {
            0.0
        } else {
            (2.0 * intersectionCount) / (qTokens.size + cTokens.size).toDouble()
        }
        val minTokenCoverage = if (min(qTokens.size, cTokens.size) == 0) {
            0.0
        } else {
            intersectionCount.toDouble() / min(qTokens.size, cTokens.size).toDouble()
        }
        val charSim = normalizedSimilarity(qCore, cCore)

        // High character similarity (e.g., 1-2 character typo: "Chernobil" vs "Chernobyl", "Avtar..." vs "Avatar...")
        if (charSim >= 0.88 && qCore.length >= 4 && cCore.length >= 4) {
            val score = (82 + ((charSim - 0.88) * 100.0).toInt()).coerceIn(82, 93)
            return SubtitleTitleMatchResult(
                score = score,
                confidence = SubtitleMatchConfidence.CONFIRMED,
                isAliasMatch = viaInputAlias,
                reasonCode = "FUZZY_SPELLING_CONFIRMED"
            )
        }

        if (tokenDice >= 0.80 && minTokenCoverage >= 0.80) {
            val score = (80 + (tokenDice * 12.0).toInt()).coerceIn(82, 90)
            return SubtitleTitleMatchResult(
                score = score,
                confidence = SubtitleMatchConfidence.CONFIRMED,
                isAliasMatch = viaInputAlias,
                reasonCode = "HIGH_TOKEN_OVERLAP"
            )
        }

        // Probable match: strong prefix/containment or moderate fuzzy match
        if ((minTokenCoverage >= 0.95 && min(qTokens.size, cTokens.size) >= 1 && tokenDice >= 0.40) ||
            (tokenDice >= 0.60 && charSim >= 0.58) ||
            (charSim >= 0.76 && min(qCore.length, cCore.length) >= 5)
        ) {
            val rawScore = max(
                (tokenDice * 85.0).toInt(),
                (charSim * 82.0).toInt()
            ).coerceIn(58, 78)
            return SubtitleTitleMatchResult(
                score = rawScore,
                confidence = SubtitleMatchConfidence.PROBABLE,
                isAliasMatch = viaInputAlias,
                isPrefixOrPartialMatch = true,
                reasonCode = "PROBABLE_PARTIAL_OR_FUZZY"
            )
        }

        return SubtitleTitleMatchResult(
            score = max((tokenDice * 55.0).toInt(), (charSim * 50.0).toInt()).coerceIn(0, 55),
            confidence = null,
            reasonCode = "LOW_SIMILARITY"
        )
    }

    private fun splitTitleSegments(raw: String): List<String> =
        raw.split(Regex("""\s*[:–—-]\s*"""))
            .map { stripArticles(normalizeTitle(it, stripTrailingYear = true)) }
            .filter { it.isNotEmpty() }

    private fun scoreSegmentRelationship(
        qCore: String,
        cCore: String,
        qParts: List<String>,
        cParts: List<String>
    ): SubtitleTitleMatchResult? {
        // Multi-word subtitle part matches full other title (e.g. "The Last Airbender" in "Avatar: The Last Airbender")
        if (qParts.size >= 2) {
            val qSubtitle = qParts.drop(1).joinToString(" ")
            if (qSubtitle.split(' ').size >= 2 && qSubtitle == cCore) {
                return SubtitleTitleMatchResult(
                    score = 84,
                    confidence = SubtitleMatchConfidence.CONFIRMED,
                    isAliasMatch = true,
                    reasonCode = "SUBTITLE_SEGMENT_MATCH"
                )
            }
            val qMain = qParts.first()
            if (qMain.length >= 4 && qMain == cCore) {
                return SubtitleTitleMatchResult(
                    score = 68,
                    confidence = SubtitleMatchConfidence.PROBABLE,
                    isPrefixOrPartialMatch = true,
                    reasonCode = "MAIN_PREFIX_MATCH"
                )
            }
        }
        if (cParts.size >= 2) {
            val cSubtitle = cParts.drop(1).joinToString(" ")
            if (cSubtitle.split(' ').size >= 2 && cSubtitle == qCore) {
                return SubtitleTitleMatchResult(
                    score = 84,
                    confidence = SubtitleMatchConfidence.CONFIRMED,
                    isAliasMatch = true,
                    reasonCode = "CANDIDATE_SUBTITLE_MATCH"
                )
            }
            val cMain = cParts.first()
            if (cMain.length >= 4 && cMain == qCore) {
                return SubtitleTitleMatchResult(
                    score = 68,
                    confidence = SubtitleMatchConfidence.PROBABLE,
                    isPrefixOrPartialMatch = true,
                    reasonCode = "CANDIDATE_PREFIX_MATCH"
                )
            }
        }
        return null
    }

    internal fun hasConflictingSequelNumber(normA: String, normB: String): Boolean {
        val seqA = extractExplicitSequelNumber(normA)
        val seqB = extractExplicitSequelNumber(normB)
        if (seqA == null && seqB == null) return false
        if (seqA != null && seqB != null) return seqA != seqB

        // Only one side has an explicit sequel marker (e.g., "dune" vs "dune part 2", "toy story" vs "toy story 3").
        // Conflict applies when they share the same base prefix!
        val baseA = stripSequelSuffix(stripArticles(normA))
        val baseB = stripSequelSuffix(stripArticles(normB))
        return baseA.isNotEmpty() && baseA == baseB
    }

    private fun extractExplicitSequelNumber(normalized: String): String? {
        sequelMarkerRegex.find(normalized)?.let { match ->
            val raw = match.groupValues[1].lowercase(Locale.ROOT)
            return wordSequelNumbers[raw] ?: raw
        }
        trailingSequelNumberRegex.matchEntire(normalized)?.let { match ->
            val num = match.groupValues[2].lowercase(Locale.ROOT)
            return wordSequelNumbers[num] ?: num
        }
        return null
    }

    private fun stripSequelSuffix(core: String): String {
        val withoutPart = sequelMarkerRegex.replace(core, "").replace(Regex("""\s+"""), " ").trim()
        val trailing = trailingSequelNumberRegex.matchEntire(withoutPart)
        return (trailing?.groupValues?.get(1) ?: withoutPart).trim()
    }

    private fun areKnownAliases(qNorm: String, cNorm: String, qCore: String, cCore: String): Boolean {
        for (group in canonicalAliasGroups) {
            val coreGroup = group.mapTo(HashSet(), ::stripArticles)
            val qInGroup = qNorm in group || qCore in coreGroup
            val cInGroup = cNorm in group || cCore in coreGroup
            if (qInGroup && cInGroup) return true
        }
        return false
    }

    private fun countFuzzyTokenMatches(qTokens: List<String>, cTokens: List<String>): Int {
        if (qTokens.isEmpty() || cTokens.isEmpty()) return 0
        val used = BooleanArray(cTokens.size)
        var count = 0
        for (qt in qTokens) {
            var matchedIdx = -1
            for (idx in cTokens.indices) {
                if (used[idx]) continue
                val ct = cTokens[idx]
                if (qt == ct || (qt.length >= 5 && ct.length >= 5 && normalizedSimilarity(qt, ct) >= 0.83)) {
                    matchedIdx = idx
                    break
                }
            }
            if (matchedIdx >= 0) {
                used[matchedIdx] = true
                count += 1
            }
        }
        return count
    }

    internal fun normalizedSimilarity(a: String, b: String): Double {
        if (a == b) return 1.0
        val maxLen = max(a.length, b.length)
        if (maxLen == 0) return 1.0
        val distance = levenshteinDistance(a, b)
        return (1.0 - distance.toDouble() / maxLen.toDouble()).coerceIn(0.0, 1.0)
    }

    private fun levenshteinDistance(a: String, b: String): Int {
        if (a == b) return 0
        if (a.isEmpty()) return b.length
        if (b.isEmpty()) return a.length
        var prev = IntArray(b.length + 1) { it }
        var curr = IntArray(b.length + 1)
        for (i in a.indices) {
            curr[0] = i + 1
            val ca = a[i]
            for (j in b.indices) {
                val cost = if (ca == b[j]) 0 else 1
                curr[j + 1] = minOf(
                    curr[j] + 1,
                    prev[j + 1] + 1,
                    prev[j] + cost
                )
            }
            val swap = prev
            prev = curr
            curr = swap
        }
        return prev[b.length]
    }

    /**
     * Year scoring helper: year is NEVER mandatory and NEVER rejects a candidate on its own.
     * Exact year gives a small positive boost; different year gives a small soft adjustment.
     */
    fun scoreYearAdjustment(requestedYear: Int?, candidateYear: Int?): Int {
        if (requestedYear == null || candidateYear == null) return 0
        val diff = abs(requestedYear - candidateYear)
        return when {
            diff == 0 -> 8
            diff == 1 -> 4
            diff <= 3 -> -2
            else -> -6
        }
    }

    /**
     * Unified episode/season extractor across S01E02, 1x02, Season 1 Episode 2, E02,
     * and Arabic/Persian digits & phrases.
     */
    fun extractEpisodeMarker(rawText: String, fallbackSeason: Int? = null): ExtractedEpisodeMarker {
        if (rawText.isBlank()) {
            return ExtractedEpisodeMarker(season = null, episode = null)
        }
        val normalized = normalizeDigits(rawText)
        val isPackPhrase = seasonPackPhraseRegex.containsMatchIn(normalized)

        val sxxMatches = multiSxxExxRegex.findAll(normalized).toList()
        if (sxxMatches.isNotEmpty()) {
            val first = sxxMatches.first()
            val season = first.groupValues[1].toIntOrNull()
            val epStart = first.groupValues[2].toIntOrNull()
            val epRangeEnd = first.groupValues[3].toIntOrNull()
            val distinctEpisodes = sxxMatches.mapNotNull { it.groupValues[2].toIntOrNull() }.distinct()
            val isMulti = (epRangeEnd != null && epStart != null && epRangeEnd != epStart) ||
                distinctEpisodes.size > 1
            return ExtractedEpisodeMarker(
                season = season,
                episode = epStart,
                endEpisode = epRangeEnd,
                isExplicitMultiEpisode = isMulti,
                isSeasonPack = isPackPhrase
            )
        }

        nxnnRegex.find(normalized)?.let { match ->
            val season = match.groupValues[1].toIntOrNull()
            val epStart = match.groupValues[2].toIntOrNull()
            val epEnd = match.groupValues[3].toIntOrNull()
            return ExtractedEpisodeMarker(
                season = season,
                episode = epStart,
                endEpisode = epEnd,
                isExplicitMultiEpisode = epEnd != null && epStart != null && epEnd != epStart,
                isSeasonPack = isPackPhrase
            )
        }

        seasonEpisodeWordsRegex.find(normalized)?.let { match ->
            return ExtractedEpisodeMarker(
                season = match.groupValues[1].toIntOrNull(),
                episode = match.groupValues[2].toIntOrNull(),
                isSeasonPack = isPackPhrase
            )
        }

        arabicSeasonEpisodeRegex.find(normalized)?.let { match ->
            val rawSeason = match.groupValues[1]
            val season = rawSeason.toIntOrNull() ?: arabicOrdinalSeasons[rawSeason]
            val episode = match.groupValues[2].toIntOrNull()
            return ExtractedEpisodeMarker(
                season = season,
                episode = episode,
                isSeasonPack = isPackPhrase
            )
        }

        val detectedSeason = seasonOnlyRegex.find(normalized)?.let { m ->
            m.groupValues[1].toIntOrNull()
                ?: m.groupValues[2].toIntOrNull()
                ?: m.groupValues[3].let { raw -> raw.toIntOrNull() ?: arabicOrdinalSeasons[raw] }
        } ?: fallbackSeason

        val standaloneEpisode = standaloneEpisodeRegex.find(normalized)?.let { m ->
            m.groupValues.drop(1).firstOrNull { it.isNotEmpty() }?.toIntOrNull()
        }

        return ExtractedEpisodeMarker(
            season = detectedSeason,
            episode = standaloneEpisode,
            isSeasonPack = isPackPhrase || (detectedSeason != null && standaloneEpisode == null)
        )
    }
}
