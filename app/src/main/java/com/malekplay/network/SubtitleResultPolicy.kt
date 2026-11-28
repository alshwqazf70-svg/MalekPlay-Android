package com.malekplay.network

import java.util.Locale

/** Pure provider-result policy, kept independent from Android and HTTP for JVM tests. */
internal object SubtitleResultPolicy {
    fun combineCandidates(candidateResults: Iterable<List<OnlineSubtitle>>): List<OnlineSubtitle> =
        candidateResults.flatten().distinctBy { it.provider + ":" + it.sourceId }

    fun combineCandidates(vararg groups: List<OnlineSubtitle>): List<OnlineSubtitle> =
        combineCandidates(groups.asList())

    /**
     * A provider's episode filters can be overly strict or incomplete. Retry with
     * the title when scoped candidates are incomplete (for example, one requested
     * language is missing), preserving scoped hits and later rejecting explicit
     * neighbouring episodes while retaining unnumbered language fallbacks.
     */
    fun <T> withEpisodeFallback(
        season: Int?,
        episode: Int?,
        episodeSearch: () -> List<T>,
        titleSearch: () -> List<T>,
        shouldFallback: (List<T>) -> Boolean = { it.isEmpty() }
    ): List<T> {
        val scopedResults = episodeSearch()
        if (season == null && episode == null) return scopedResults
        if (!shouldFallback(scopedResults)) return scopedResults
        return scopedResults + titleSearch()
    }

    /**
     * Checks whether [results] already contain confirmed matches in both Arabic and English
     * after applying episode/season filtering. Prevents wrong-episode or weak partial hits from
     * prematurely stopping multi-provider search.
     */
    fun hasConfirmedBilingualCoverage(
        results: List<OnlineSubtitle>,
        season: Int?,
        episode: Int?,
        queryTitle: String? = null,
        queryYear: Int? = null
    ): Boolean {
        if (results.isEmpty()) return false
        val ranked = rankAndFilter(results, "ar,en", season, episode, queryTitle, queryYear)
        val confirmedLanguages = ranked
            .filter { it.matchConfidence == SubtitleMatchConfidence.CONFIRMED }
            .map { SubtitleQueryCleaner.normalizeLanguage(it.language) }
            .toSet()
        return confirmedLanguages.containsAll(setOf("ar", "en"))
    }

    /**
     * Seasons and episodes are exposed only when a provider result explicitly
     * identifies them. Requested search scope is deliberately not used here.
     */
    fun availableSeasons(results: List<OnlineSubtitle>): List<Int> = results.mapNotNull { result ->
        result.providerSeasonNumber?.takeIf { it > 0 } ?: parseReleaseEpisode(result.release)?.first
    }.distinct().sorted()

    private fun normalizeEpisodeRelease(release: String): String =
        SubtitleQueryCleaner.normalizeDigits(release).replace(Regex("[._]+"), " ")

    internal fun isSeasonPackRelease(release: String): Boolean = Regex(
        """(?i)(?:\b(?:full\s+season|season\s+pack|all\s+episodes|complete\s+season(?:\s*0*\d+)?|season\s*0*\d+\s*(?:complete|pack|batch|full)|s0*\d{1,2}\s*(?:complete|pack|full))\b|الموسم\s*الكامل|موسم\s*كامل|جميع\s*الحلقات|كامل\s*الموسم)"""
    ).containsMatchIn(normalizeEpisodeRelease(release))

    internal fun isMultiEpisodeRange(release: String, season: Int? = null): Boolean {
        val normalized = normalizeEpisodeRelease(release)
        val seasonEpisodeRange = Regex(
            """(?i)\bS0*(\d{1,2})\s*E0*(\d{1,3})\s*(?:-|–|—|~|\bto\b|\bthrough\b|\band\b|&|,|\+|E)\s*(?:S0*(\d{1,2})\s*)?E?0*(\d{1,3})\b"""
        )
        val adjacentMultiEpisode = Regex(
            """(?i)\bS0*(\d{1,2})\s*E0*(\d{1,3})E0*(\d{1,3})\b"""
        )
        val xEpisodeRange = Regex(
            """(?i)\b0*(\d{1,2})\s*x\s*0*(\d{1,3})\s*(?:-|–|—|~|\bto\b|\bthrough\b)\s*(?:(0*\d{1,2})\s*x\s*)?0*(\d{1,3})\b"""
        )
        val namedEpisodeRange = Regex(
            """(?i)\bSeason\s*0*(\d{1,2})\s+Episodes?\s*0*(\d{1,3})\s*(?:-|–|—|~|\bto\b|\bthrough\b)\s*(?:Episode\s*)?0*(\d{1,3})\b"""
        )
        val episodeOnlyRange = Regex(
            """(?i)(?:\b(?:Episodes?|Ep\.?)\s*0*(\d{1,3})\s*(?:-|–|—|~|\bto\b)\s*0*(\d{1,3})\b|(?:الحلقة|حلقة)\s*0*(\d{1,3})\s*(?:-|–|—|~|إلى|الى)\s*0*(\d{1,3}))"""
        )

        val seasonRange = seasonEpisodeRange.findAll(normalized).any { match ->
            val firstSeason = match.groupValues[1].toIntOrNull()
            val firstEpisode = match.groupValues[2].toIntOrNull()
            val lastSeason = match.groupValues[3].takeIf { it.isNotBlank() }?.toIntOrNull() ?: firstSeason
            val lastEpisode = match.groupValues[4].toIntOrNull()
            (season == null || firstSeason == season || lastSeason == season) &&
                firstEpisode != null && lastEpisode != null &&
                (firstSeason != lastSeason || lastEpisode > firstEpisode)
        }
        val adjacentRange = adjacentMultiEpisode.findAll(normalized).any { match ->
            val firstSeason = match.groupValues[1].toIntOrNull()
            val firstEpisode = match.groupValues[2].toIntOrNull()
            val lastEpisode = match.groupValues[3].toIntOrNull()
            (season == null || firstSeason == season) &&
                firstEpisode != null && lastEpisode != null && lastEpisode > firstEpisode
        }
        val xRange = xEpisodeRange.findAll(normalized).any { match ->
            val firstSeason = match.groupValues[1].toIntOrNull()
            val firstEpisode = match.groupValues[2].toIntOrNull()
            val lastSeason = match.groupValues[3].takeIf { it.isNotBlank() }?.toIntOrNull() ?: firstSeason
            val lastEpisode = match.groupValues[4].toIntOrNull()
            (season == null || firstSeason == season || lastSeason == season) &&
                firstEpisode != null && lastEpisode != null &&
                (firstSeason != lastSeason || lastEpisode > firstEpisode)
        }
        val namedRange = namedEpisodeRange.findAll(normalized).any { match ->
            val firstSeason = match.groupValues[1].toIntOrNull()
            val firstEpisode = match.groupValues[2].toIntOrNull()
            val lastEpisode = match.groupValues[3].toIntOrNull()
            (season == null || firstSeason == season) &&
                firstEpisode != null && lastEpisode != null && lastEpisode > firstEpisode
        }
        val epRange = episodeOnlyRange.findAll(normalized).any { match ->
            val a = (match.groupValues[1].ifEmpty { match.groupValues[3] }).toIntOrNull()
            val b = (match.groupValues[2].ifEmpty { match.groupValues[4] }).toIntOrNull()
            a != null && b != null && b > a
        }
        return seasonRange || adjacentRange || xRange || namedRange || epRange
    }

    /** Returns only individually identified episode files for the selected season. */
    fun availableEpisodes(results: List<OnlineSubtitle>, season: Int): List<Int> = results.mapNotNull { result ->
        if (result.fullSeasonPack || isSeasonPackRelease(result.release)) return@mapNotNull null
        val parsed = parseReleaseEpisode(result.release)
        val providerSeason = result.providerSeasonNumber?.takeIf { it > 0 }
        val actualSeason = providerSeason ?: parsed?.first
        if (actualSeason != season) return@mapNotNull null
        if (isMultiEpisodeRange(result.release, season)) return@mapNotNull null
        if (providerSeason != null && parsed?.first != null &&
            parsed.first != providerSeason && result.providerEpisodeNumber == null
        ) return@mapNotNull null
        val actualEpisode = result.providerEpisodeNumber?.takeIf { it > 0 } ?: parsed?.second
            ?: return@mapNotNull null
        val end = result.providerEpisodeEnd?.takeIf { it > 0 }
        if (end != null && end != actualEpisode) return@mapNotNull null
        actualEpisode
    }.distinct().sorted()

    /**
     * Extracts `(season, episode)` from release names supporting `S01E02`, `S01.E02`, `1x02`,
     * `Season 1 Episode 2`, Arabic `الموسم 1 الحلقة 2`, Arabic/Persian digits, and partial
     * season-only `(S, null)` or episode-only `(null, E)` tags.
     */
    internal fun parseReleaseEpisode(release: String): Pair<Int?, Int?>? {
        val normalized = SubtitleQueryCleaner.normalizeDigits(release)
        val fullPatterns = listOf(
            Regex("(?i)\\bS0*(\\d{1,2})[ ._-]*E0*(\\d{1,3})\\b"),
            Regex("(?i)\\b0*(\\d{1,2})\\s*x\\s*0*(\\d{1,3})\\b"),
            Regex("(?i)\\bSeason[ ._-]*0*(\\d{1,2})[ ._-]*(?:Episode|Ep\\.?)[ ._-]*0*(\\d{1,3})\\b"),
            Regex("(?:الموسم|موسم|الجزء|جزء|ج)[ ._-]*0*(\\d{1,2})[ ._-]*(?:الحلقة|الحلقه|حلقة|حلقه|ح)[ ._-]*0*(\\d{1,3})")
        )
        for (pattern in fullPatterns) {
            val match = pattern.find(normalized) ?: continue
            val season = match.groupValues[1].toIntOrNull() ?: continue
            val episode = match.groupValues[2].toIntOrNull() ?: continue
            if (season > 0 && episode > 0) return season to episode
        }
        val seasonOnly = Regex(
            "(?i)(?:\\b(?:Season|S)[ ._-]*0*(\\d{1,2})(?![ ._-]*E\\d|\\d)\\b|(?:الموسم|موسم)[ ._-]*0*(\\d{1,2}))"
        ).find(normalized)?.let { m ->
            (m.groupValues[1].ifEmpty { m.groupValues[2] }).toIntOrNull()?.takeIf { it > 0 }
        }
        val episodeOnly = Regex(
            "(?i)(?:\\b(?:Episode|Ep\\.?)[ ._-]*0*(\\d{1,3})\\b|(?<![A-Za-z0-9])E0*(\\d{2,3})\\b|(?:الحلقة|الحلقه|حلقة|حلقه)[ ._-]*0*(\\d{1,3}))"
        ).find(normalized)?.let { m ->
            (m.groupValues[1].ifEmpty { m.groupValues[2].ifEmpty { m.groupValues[3] } }).toIntOrNull()?.takeIf { it > 0 }
        }
        return if (seasonOnly != null || episodeOnly != null) {
            seasonOnly to episodeOnly
        } else {
            null
        }
    }

    fun rankAndFilter(
        results: List<OnlineSubtitle>,
        languageFilter: String,
        season: Int? = null,
        episode: Int? = null,
        queryTitle: String? = null,
        queryYear: Int? = null
    ): List<OnlineSubtitle> {
        val requestedList = languageFilter.split(',')
            .map(SubtitleQueryCleaner::normalizeLanguage)
            .filter { it.isNotBlank() }
        val wanted = requestedList.filter { it == "ar" || it == "en" }.toSet()
            .ifEmpty { if (requestedList.isNotEmpty()) requestedList.toSet() else setOf("ar", "en") }

        val compatible = results.filter { result ->
            if (SubtitleQueryCleaner.normalizeLanguage(result.language) !in wanted) return@filter false
            if (season == null && episode == null) return@filter true

            val providerSeason = result.providerSeasonNumber?.takeIf { it > 0 }
            val providerEpisode = result.providerEpisodeNumber?.takeIf { it > 0 }

            if (episode != null) {
                if (result.fullSeasonPack || isSeasonPackRelease(result.release) ||
                    isMultiEpisodeRange(result.release, season)
                ) return@filter false
                if (providerEpisode != null && providerEpisode != episode) return@filter false
                if (result.providerEpisodeEnd != null &&
                    (providerEpisode == null || result.providerEpisodeEnd != providerEpisode)
                ) return@filter false
            }

            if (season != null && providerSeason != null && providerSeason != season) {
                return@filter false
            }

            val releaseEpisode = parseReleaseEpisode(result.release)
            if (releaseEpisode != null) {
                if (season != null && providerSeason == null &&
                    releaseEpisode.first != null && releaseEpisode.first != season
                ) {
                    return@filter false
                }
                if (episode != null && providerEpisode == null &&
                    releaseEpisode.second != null && releaseEpisode.second != episode
                ) {
                    return@filter false
                }
            }
            // Non-pack items with missing season or missing episode remain selectable as POSSIBLE matches!
            true
        }

        val annotated = compatible.map { item ->
            annotateCandidate(item, season, episode, queryTitle, queryYear)
        }

        return annotated.sortedWith(
            compareBy<OnlineSubtitle> { item -> episodeMatchTier(item, season, episode) }
                .thenBy { item -> titleRelevanceTier(item) }
                .thenBy { item ->
                    val lang = SubtitleQueryCleaner.normalizeLanguage(item.language)
                    when {
                        lang == "ar" && "ar" in wanted -> 0
                        requestedList.contains(lang) -> requestedList.indexOf(lang) + 1
                        else -> 2
                    }
                }
                .thenBy { item ->
                    if (item.matchConfidence == SubtitleMatchConfidence.CONFIRMED) 0 else 1
                }
                .thenByDescending { item -> item.matchScore ?: 85 }
                .thenByDescending { item -> providerMetadataQuality(item) }
                .thenByDescending { item -> item.downloads }
        )
    }

    private fun episodeMatchTier(
        item: OnlineSubtitle,
        season: Int?,
        episode: Int?
    ): Int {
        if (season == null && episode == null) return 0
        val parsed = parseReleaseEpisode(item.release)
        val effSeason = item.providerSeasonNumber?.takeIf { it > 0 } ?: parsed?.first
        val effEpisode = item.providerEpisodeNumber?.takeIf { it > 0 } ?: parsed?.second
        return when {
            season != null && episode != null -> when {
                effSeason == season && effEpisode == episode -> 0
                effSeason == null && effEpisode == episode -> 1
                effSeason == season && effEpisode == null -> 2
                else -> 3
            }
            season == null && episode != null -> if (effEpisode == episode) 0 else 2
            season != null && episode == null -> if (effSeason == season) 0 else 2
            else -> 0
        }
    }

    private fun titleRelevanceTier(item: OnlineSubtitle): Int {
        val score = item.matchScore ?: return 0
        return when {
            score >= SubtitleTitleMatcher.STRONG_MATCH_THRESHOLD -> 0
            score >= 60 -> 1
            else -> 2
        }
    }

    private fun providerMetadataQuality(item: OnlineSubtitle): Int {
        var bonus = 0
        if ((item.providerSeasonNumber ?: 0) > 0 && (item.providerEpisodeNumber ?: 0) > 0) bonus += 4
        when (item.format.lowercase(Locale.ROOT)) {
            "srt" -> bonus += 3
            "ass", "ssa", "vtt" -> bonus += 2
        }
        return bonus
    }

    private fun annotateCandidate(
        item: OnlineSubtitle,
        season: Int?,
        episode: Int?,
        queryTitle: String?,
        queryYear: Int?
    ): OnlineSubtitle {
        var score = item.matchScore
        var titleStrong = score == null || score >= SubtitleTitleMatcher.STRONG_MATCH_THRESHOLD

        if (!queryTitle.isNullOrBlank()) {
            val candidateTitle = item.matchedTitle?.takeIf { it.isNotBlank() }
                ?: SubtitleQueryCleaner.clean(item.release).title.ifBlank { item.release }
            val eval = SubtitleTitleMatcher.evaluate(
                queryTitle = queryTitle,
                candidateTitle = candidateTitle,
                queryYear = queryYear,
                candidateYear = item.candidateYear,
                requestedMediaType = if (season != null || episode != null) "tv" else "any",
                allowProviderCrossScriptCandidate = true
            )
            score = if (score == null) eval.score else maxOf(score, eval.score)
            titleStrong = eval.isExactOrStrongMatch || (score >= SubtitleTitleMatcher.STRONG_MATCH_THRESHOLD)
        }

        val parsed = parseReleaseEpisode(item.release)
        val effSeason = item.providerSeasonNumber?.takeIf { it > 0 } ?: parsed?.first
        val effEpisode = item.providerEpisodeNumber?.takeIf { it > 0 } ?: parsed?.second
        val episodeConfirmed = when {
            season != null && episode != null -> effSeason == season && effEpisode == episode
            episode != null -> effEpisode == episode
            season != null -> effSeason == season
            else -> true
        }

        val confidence = if (episodeConfirmed && titleStrong) {
            SubtitleMatchConfidence.CONFIRMED
        } else {
            SubtitleMatchConfidence.POSSIBLE
        }

        if (score == item.matchScore && confidence == item.matchConfidence) return item
        return item.copy(matchScore = score, matchConfidence = confidence)
    }
}

/** Access-ordered bounded cache; callers filter language after retrieving combined results. */
internal class SubtitleSearchResultCache(private val capacity: Int = 12) {
    private val entries = object : LinkedHashMap<String, List<OnlineSubtitle>>(capacity, 0.75f, true) {
        override fun removeEldestEntry(eldest: MutableMap.MutableEntry<String, List<OnlineSubtitle>>?) =
            size > capacity
    }

    @Synchronized
    fun get(query: String): List<OnlineSubtitle>? = entries[query]?.toList()

    @Synchronized
    fun put(query: String, results: List<OnlineSubtitle>) {
        if (results.isEmpty()) {
            entries.remove(query)
        } else {
            entries[query] = results.toList()
        }
    }

    @Synchronized
    fun clear() = entries.clear()
}
