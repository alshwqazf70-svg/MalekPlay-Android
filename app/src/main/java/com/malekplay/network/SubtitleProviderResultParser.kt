package com.malekplay.network

import java.util.Locale
import org.json.JSONArray

internal data class SubDlWorkCandidate(
    val index: Int,
    val matchedTitle: String,
    val year: Int?,
    val mediaType: String,
    val imdbId: String?,
    val sdId: Long?,
    val titleScore: Int,
    val combinedScore: Int,
    val confidence: SubtitleMatchConfidence,
    val reasonCode: String
)

internal data class SubDlEvaluationResult(
    val firstResultMatch: SubDlWorkCandidate?,
    val bestMatch: SubDlWorkCandidate?
)

/** Pure normalization shared by provider payload adapters and JVM regression tests. */
internal object SubtitleProviderResultParser {
    private val supportedFormats = setOf("srt", "ass", "ssa", "vtt")
    private val validImdbPattern = Regex("""tt\d{5,12}""")

    fun language(raw: String): String = SubtitleQueryCleaner.normalizeLanguage(raw)

    fun format(raw: String): String? = raw.trim().lowercase(Locale.ROOT)
        .takeIf { it in supportedFormats }

    fun release(primary: String, fallback: String): String =
        primary.trim().takeIf { it.isNotBlank() } ?: fallback.trim().ifBlank { "Subtitle" }

    fun downloadCount(value: Int): Int = value.coerceAtLeast(0)

    /** Confirms that SubDL's subtitle array belongs to the requested work using exact normalized identity. */
    fun subDlHasExactTitleMatch(results: JSONArray, title: String, year: Int?, mediaType: String): Boolean {
        val wanted = normalizeIdentityTitle(title)
        if (wanted.isBlank() || results.length() == 0) return false
        // SubDL's v1 response attaches `subtitles` to results[0], not to every result.
        val item = results.optJSONObject(0) ?: return false
        val candidateType = item.optString("type").trim().lowercase(Locale.ROOT)
        val candidateYear = item.optInt("year").takeIf { it > 0 }
        val names = listOf(item.optString("name"), item.optString("original_name"), item.optString("second_name"))
        return (candidateType.isBlank() || mediaType.equals("any", true) || candidateType == mediaType.lowercase(Locale.ROOT)) &&
            (year == null || candidateYear == null || candidateYear == year) &&
            names.any { normalizeIdentityTitle(it) == wanted }
    }

    /** Returns an IMDb identity when SubDL confirms exact normalized title/year/type. */
    fun subDlImdbId(results: JSONArray, title: String, year: Int?, mediaType: String): String? {
        val wanted = normalizeIdentityTitle(title)
        if (wanted.isBlank()) return null
        for (index in 0 until results.length()) {
            val item = results.optJSONObject(index) ?: continue
            val candidateType = item.optString("type").trim().lowercase(Locale.ROOT)
            if (candidateType.isNotBlank() && !mediaType.equals("any", true) &&
                candidateType != mediaType.lowercase(Locale.ROOT)
            ) continue
            val candidateYear = item.optInt("year").takeIf { it > 0 }
            if (year != null && candidateYear != null && candidateYear != year) continue
            val names = listOf(item.optString("name"), item.optString("original_name"), item.optString("second_name"))
            if (names.none { normalizeIdentityTitle(it) == wanted }) continue
            val id = item.optString("imdb_id").trim()
            if (validImdbPattern.matches(id)) return id
        }
        return null
    }

    /**
     * Flexible multi-candidate SubDL work evaluator:
     * - Inspects all entries in `results` (not only `results[0]`).
     * - Matches aliases, original names, second names, punctuation variations, and partial prefixes.
     * - Treats year as an optional soft ranking bonus rather than a blocking filter.
     */
    fun evaluateSubDlResults(
        results: JSONArray,
        title: String,
        year: Int?,
        mediaType: String,
        aliases: Collection<String> = emptyList()
    ): SubDlEvaluationResult {
        if (title.isBlank() || results.length() == 0) {
            return SubDlEvaluationResult(firstResultMatch = null, bestMatch = null)
        }
        val wantedType = mediaType.trim().lowercase(Locale.ROOT)
        var firstMatch: SubDlWorkCandidate? = null
        var bestMatch: SubDlWorkCandidate? = null

        for (index in 0 until results.length()) {
            val item = results.optJSONObject(index) ?: continue
            val candidateType = item.optString("type").trim().lowercase(Locale.ROOT)
            if (wantedType.isNotBlank() && wantedType != "any" &&
                candidateType.isNotBlank() && candidateType != wantedType
            ) {
                continue
            }
            val names = listOf(
                item.optString("name"),
                item.optString("original_name"),
                item.optString("second_name")
            ).map { it.trim() }.filter { it.isNotEmpty() }
            if (names.isEmpty()) continue

            val titleMatch = SubtitleTitleMatcher.matchTitle(title, names, aliases)
            if (!titleMatch.accepted || titleMatch.confidence == null) continue

            val candidateYear = item.optInt("year").takeIf { it in 1900..2099 }
            val yearBonus = SubtitleTitleMatcher.scoreYearAdjustment(year, candidateYear)
            val combinedScore = (titleMatch.score + yearBonus).coerceIn(1, 108)
            val imdbId = item.optString("imdb_id").trim().takeIf { validImdbPattern.matches(it) }
            val sdId = item.optLong("sd_id", 0L).takeIf { it > 0L }

            val candidate = SubDlWorkCandidate(
                index = index,
                matchedTitle = names.first(),
                year = candidateYear,
                mediaType = candidateType,
                imdbId = imdbId,
                sdId = sdId,
                titleScore = titleMatch.score,
                combinedScore = combinedScore,
                confidence = titleMatch.confidence,
                reasonCode = titleMatch.reasonCode
            )
            if (index == 0) {
                firstMatch = candidate
            }
            if (bestMatch == null || candidate.combinedScore > bestMatch.combinedScore) {
                bestMatch = candidate
            }
        }
        return SubDlEvaluationResult(firstResultMatch = firstMatch, bestMatch = bestMatch)
    }

    private fun normalizeIdentityTitle(value: String): String =
        java.text.Normalizer.normalize(value, java.text.Normalizer.Form.NFD)
            .replace(Regex("\\p{Mn}+"), "")
            .lowercase(Locale.ROOT)
            .replace(Regex("[^\\p{L}\\p{N}]+"), " ")
            .trim().replace(Regex("\\s+"), " ")

    fun subDlSubtitle(
        url: String,
        releaseName: String,
        languageCode: String,
        formatName: String,
        downloads: Int,
        fallbackTitle: String,
        providerSeason: Int? = null,
        providerEpisode: Int? = null,
        providerEpisodeEnd: Int? = null,
        fullSeasonPack: Boolean = false,
        matchedTitle: String? = null,
        matchedYear: Int? = null,
        matchScore: Int? = null,
        matchConfidence: SubtitleMatchConfidence = SubtitleMatchConfidence.CONFIRMED,
        matchReasonCode: String? = null
    ): OnlineSubtitle? {
        val source = url.trim()
        val language = language(languageCode)
        if (source.isBlank() || language !in setOf("ar", "en")) return null
        val release = release(releaseName, fallbackTitle)
        val extension = format(formatName)
            ?: format(release.substringAfterLast('.', "srt"))
            ?: "srt"
        return OnlineSubtitle(
            fileId = 0L,
            language = language,
            release = release,
            downloads = downloadCount(downloads),
            format = extension,
            sourceId = source,
            provider = "subdl",
            providerSeasonNumber = providerSeason,
            providerEpisodeNumber = providerEpisode,
            providerEpisodeEnd = providerEpisodeEnd,
            fullSeasonPack = fullSeasonPack,
            matchedTitle = matchedTitle,
            matchedYear = matchedYear,
            matchScore = matchScore,
            matchConfidence = matchConfidence,
            matchReasonCode = matchReasonCode
        )
    }
}
