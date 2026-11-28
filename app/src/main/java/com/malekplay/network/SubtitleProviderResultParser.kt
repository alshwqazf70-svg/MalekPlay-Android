package com.malekplay.network

import java.text.Normalizer
import java.util.Locale
import org.json.JSONArray
import org.json.JSONObject

internal data class SubDlCandidateIdentity(
    val index: Int,
    val name: String,
    val originalName: String,
    val year: Int?,
    val mediaType: String,
    val sdId: Long?,
    val imdbId: String?,
    val evaluation: TitleMatchEvaluation
)

/** Pure normalization and flexible parent-identity evaluation shared by provider adapters and JVM tests. */
internal object SubtitleProviderResultParser {
    private val supportedFormats = setOf("srt", "ass", "ssa", "vtt")

    fun language(raw: String): String = SubtitleQueryCleaner.normalizeLanguage(raw)

    fun format(raw: String): String? = raw.trim().lowercase(Locale.ROOT)
        .takeIf { it in supportedFormats }

    fun release(primary: String, fallback: String): String =
        primary.trim().takeIf { it.isNotBlank() } ?: fallback.trim().ifBlank { "Subtitle" }

    fun downloadCount(value: Int): Int = value.coerceAtLeast(0)

    /** Confirms strict literal title/year/type equality on `results[0]` when exact verification is requested. */
    fun subDlHasExactTitleMatch(results: JSONArray, title: String, year: Int?, mediaType: String): Boolean {
        val wanted = normalizeIdentityTitle(title)
        if (wanted.isBlank() || results.length() == 0) return false
        val item = results.optJSONObject(0) ?: return false
        val candidateType = item.optString("type").trim().lowercase(Locale.ROOT)
        val candidateYear = item.optInt("year").takeIf { it > 0 }
        val names = listOf(item.optString("name"), item.optString("original_name"))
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
            if (mediaType != "any" && candidateType.isNotBlank() && candidateType != mediaType.lowercase(Locale.ROOT)) continue
            val candidateYear = item.optInt("year").takeIf { it > 0 }
            if (year != null && candidateYear != null && candidateYear != year) continue
            val names = listOf(item.optString("name"), item.optString("original_name"))
            if (names.none { normalizeIdentityTitle(it) == wanted }) continue
            val id = item.optString("imdb_id")
            if (id.matches(Regex("tt\\d{5,12}"))) return id
        }
        return null
    }

    /**
     * Evaluates all SubDL `results` entries flexibly (aliases, punctuation, Arabic/English titles,
     * prefix/subtitle variants, and optional non-disqualifying year scoring).
     */
    fun evaluateSubDlResults(
        results: JSONArray?,
        title: String,
        year: Int?,
        mediaType: String
    ): List<SubDlCandidateIdentity> {
        if (results == null || results.length() == 0) return emptyList()
        val list = ArrayList<SubDlCandidateIdentity>(results.length())
        for (index in 0 until results.length()) {
            val item = results.optJSONObject(index) ?: continue
            val name = item.optString("name").trim()
            val originalName = item.optString("original_name").trim()
            val slug = item.optString("slug").replace('-', ' ').trim()
            val candidateType = item.optString("type").trim().lowercase(Locale.ROOT)
            val candidateYear = item.optInt("year", 0).takeIf { it in 1888..2100 }
                ?: extractYearFromDate(item.optString("release_date"))
                ?: extractYearFromDate(item.optString("first_air_date"))
            val sdId = item.optLong("sd_id", 0L).takeIf { it > 0L }
            val imdbId = item.optString("imdb_id").trim()
                .takeIf { it.matches(Regex("tt\\d{5,12}")) }

            val primaryTitle = name.ifBlank { originalName.ifBlank { slug } }
            val alternates = listOf(originalName, slug).filter { it.isNotBlank() && it != primaryTitle }

            val evaluation = SubtitleTitleMatcher.evaluate(
                queryTitle = title,
                candidateTitle = primaryTitle,
                queryYear = year,
                candidateYear = candidateYear,
                requestedMediaType = mediaType,
                candidateMediaType = candidateType,
                alternateCandidateTitles = alternates,
                allowProviderCrossScriptCandidate = true
            )

            list += SubDlCandidateIdentity(
                index = index,
                name = primaryTitle,
                originalName = originalName,
                year = candidateYear,
                mediaType = candidateType,
                sdId = sdId,
                imdbId = imdbId,
                evaluation = evaluation
            )
        }
        return list
    }

    /**
     * Selects the highest-scoring strong/alias IMDb ID across all SubDL results, using year only
     * as a secondary tie-breaker rather than a hard disqualifier.
     */
    fun subDlBestImdbId(results: JSONArray?, title: String, year: Int?, mediaType: String): String? {
        return evaluateSubDlResults(results, title, year, mediaType)
            .filter { !it.imdbId.isNullOrBlank() && it.evaluation.isExactOrStrongMatch }
            .maxByOrNull { it.evaluation.score }
            ?.imdbId
    }

    private fun extractYearFromDate(rawDate: String): Int? {
        if (rawDate.length < 4) return null
        return rawDate.take(4).toIntOrNull()?.takeIf { it in 1888..2100 }
    }

    private fun normalizeIdentityTitle(value: String): String =
        Normalizer.normalize(SubtitleQueryCleaner.normalizeDigits(value), Normalizer.Form.NFD)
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
        matchScore: Int? = null,
        matchConfidence: SubtitleMatchConfidence = SubtitleMatchConfidence.CONFIRMED,
        matchedTitle: String? = null,
        candidateYear: Int? = null,
        seasonNumber: Int? = null,
        episodeNumber: Int? = null,
        downloadUrl: String? = null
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
            downloadUrl = downloadUrl,
            matchScore = matchScore,
            matchConfidence = matchConfidence,
            matchedTitle = matchedTitle,
            candidateYear = candidateYear,
            seasonNumber = seasonNumber,
            episodeNumber = episodeNumber,
            providerSeasonNumber = providerSeason,
            providerEpisodeNumber = providerEpisode,
            providerEpisodeEnd = providerEpisodeEnd,
            fullSeasonPack = fullSeasonPack
        )
    }
}
