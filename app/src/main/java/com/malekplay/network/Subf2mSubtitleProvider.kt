package com.malekplay.network

import android.net.Uri
import android.os.Build
import android.text.Html
import java.io.ByteArrayOutputStream
import java.io.IOException
import java.io.InputStream
import java.util.Locale
import java.util.concurrent.TimeUnit
import okhttp3.OkHttpClient
import okhttp3.Request

/**
 * Direct SubF2M HTML provider. Uses flexible title/alias/year candidate scoring and bounded
 * HTML/archive parsing while preserving strict episode and domain safety invariants.
 */
internal class Subf2mSubtitleProvider(
    private val client: OkHttpClient = defaultClient()
) {

    fun search(
        title: String,
        year: Int?,
        season: Int?,
        episode: Int?,
        imdbId: String?
    ): List<OnlineSubtitle> {
        val cleanTitle = title.trim()
        if (cleanTitle.isBlank() && imdbId.isNullOrBlank()) return emptyList()

        val expandedAliases = SubtitleTitleMatcher.expandSearchAliases(cleanTitle)
        val queries = buildList {
            if (!imdbId.isNullOrBlank()) add(imdbId.trim())
            for (variant in expandedAliases) {
                if (season != null && variant.any { it in 'A'..'Z' || it in 'a'..'z' }) {
                    add("${variant.trim()} - ${seasonOrdinal(season)} Season")
                }
                add(variant.trim())
            }
            if (':' in cleanTitle) add(cleanTitle.substringBefore(':').trim())
        }.filter(String::isNotBlank).distinctBy { it.lowercase(Locale.ROOT) }.take(6)

        val scoredCandidates = linkedMapOf<String, Pair<String, TitleMatchEvaluation>>()
        var anyQuerySucceeded = false
        var lastFailure: Throwable? = null

        for (query in queries) {
            val searchUrl = Uri.parse("$BASE/subtitles/searchbytitle").buildUpon()
                .appendQueryParameter("query", query.take(150))
                .appendQueryParameter("l", "")
                .build().toString()
            val html = runCatching { getText(searchUrl) }
                .onFailure { err ->
                    lastFailure = err
                    SubtitleErrorMapper.logFailure(
                        stage = SubtitlePipelineStage.SEARCH,
                        error = err,
                        provider = PROVIDER,
                        detail = "query=$query"
                    )
                }
                .getOrNull() ?: continue
            anyQuerySucceeded = true

            scoreSearchResultCandidates(html, cleanTitle.ifBlank { query }, year, season)
                .forEach { (path, labelAndEval) ->
                    val existing = scoredCandidates[path]
                    if (existing == null || labelAndEval.second.score > existing.second.score) {
                        if (scoredCandidates.size < MAX_CANDIDATE_PAGES || existing != null) {
                            scoredCandidates[path] = labelAndEval
                        }
                    }
                }
        }

        if (!anyQuerySucceeded && lastFailure != null) {
            throw lastFailure!!
        }

        val orderedCandidates = scoredCandidates.entries
            .sortedByDescending { it.value.second.score }
            .take(MAX_TITLE_RESULTS)

        val results = mutableListOf<OnlineSubtitle>()
        val languages = listOf("arabic" to "ar", "english" to "en")
        for ((path, titleAndEval) in orderedCandidates) {
            val (resultTitle, eval) = titleAndEval
            for ((languagePath, languageCode) in languages) {
                val pageUrl = "$BASE$path/$languagePath"
                val page = runCatching { getText(pageUrl, BASE) }
                    .onFailure { err ->
                        SubtitleErrorMapper.logFailure(
                            stage = SubtitlePipelineStage.SEARCH,
                            error = err,
                            provider = PROVIDER,
                            detail = "page=$pageUrl"
                        )
                    }
                    .getOrNull() ?: continue
                val parsedPage = parseSubtitlePage(
                    page = page,
                    languageCode = languageCode,
                    resultTitle = resultTitle,
                    season = season,
                    episode = episode,
                    imdbId = imdbId,
                    parentEvaluation = eval
                )
                parsedPage.forEach { candidate ->
                    if (results.none { it.sourceId == candidate.sourceId }) results += candidate
                }
                if (results.size >= MAX_RESULTS) return results
            }
            // Do not stop at a weak/possible candidate: only stop early when CONFIRMED matches
            // exist for both Arabic and English.
            val confirmedLanguages = results
                .filter { it.matchConfidence == SubtitleMatchConfidence.CONFIRMED }
                .map { it.language }
                .toSet()
            if (confirmedLanguages.containsAll(setOf("ar", "en"))) return results
        }
        return results
    }

    internal fun parseSearchResultCandidates(
        html: String,
        title: String,
        year: Int?,
        season: Int?
    ): List<Pair<String, String>> =
        scoreSearchResultCandidates(html, title, year, season)
            .sortedByDescending { it.second.second.score }
            .map { it.first to it.second.first }

    private fun scoreSearchResultCandidates(
        html: String,
        title: String,
        year: Int?,
        season: Int?
    ): List<Pair<String, Pair<String, TitleMatchEvaluation>>> {
        val byPath = linkedMapOf<String, Pair<String, TitleMatchEvaluation>>()
        for (match in TITLE_ANCHOR.findAll(html)) {
            val rawPath = decodeHtml(match.groupValues[1])
            if (!rawPath.startsWith("/subtitles/") || rawPath.contains("..")) continue
            val cleanPath = rawPath.trimEnd('/')
            val resultTitle = decodeHtml(stripTags(match.groupValues[2]))
            val eval = evaluateTitleCandidate(title, resultTitle, year, season) ?: continue
            val existing = byPath[cleanPath]
            if (existing == null || eval.score > existing.second.score) {
                byPath[cleanPath] = resultTitle to eval
            }
        }
        return byPath.entries.map { it.key to it.value }
    }

    internal fun resolveDownloadPageLink(page: String, detailUrl: String): String? {
        val raw = DOWNLOAD_BUTTON.find(page)?.groupValues?.get(1)?.let(::decodeHtml)
            ?: DOWNLOAD_HREF.find(page)?.groupValues?.get(1)?.let(::decodeHtml)
            ?: DOWNLOAD_LINK.find(page)?.groupValues?.get(1)?.let(::decodeHtml)
            ?: DOWNLOAD_FORM.find(page)?.groupValues?.get(1)?.let(::decodeHtml)
            ?: DOWNLOAD_CDN_URL.find(page)?.groupValues?.get(1)?.let(::decodeHtml)
            ?: return null
        return resolveSiteUrl(raw, detailUrl)
    }

    private fun seasonOrdinal(season: Int): String =
        SEASON_ORDINALS.getOrNull(season) ?: "Season $season"

    internal fun parseSubtitlePage(
        page: String,
        languageCode: String,
        resultTitle: String,
        season: Int?,
        episode: Int?,
        imdbId: String?,
        parentEvaluation: TitleMatchEvaluation? = null
    ): List<OnlineSubtitle> {
        val pageImdb = IMDB.find(page)?.groupValues?.get(1)
        if (!imdbId.isNullOrBlank() && pageImdb != null && pageImdb != imdbId) return emptyList()

        val pageTitle = PAGE_TITLE.find(page)?.groupValues?.get(1)
            ?.let { decodeHtml(stripTags(it)).removePrefix("Subtitles for ").trim() }
        val imdbIdentityConfirmed = !imdbId.isNullOrBlank() && pageImdb == imdbId
        if (!pageTitle.isNullOrBlank() &&
            !similarTitle(stripSeasonAndYear(resultTitle), stripSeasonAndYear(pageTitle)) &&
            !imdbIdentityConfirmed
        ) {
            return emptyList()
        }

        val candidateYear = YEAR.find(resultTitle)?.groupValues?.get(1)?.toIntOrNull()
        val cleanMatchedTitle = stripSeasonAndYear(resultTitle)
        val parsed = mutableListOf<OnlineSubtitle>()
        val unnumberedFallbacks = mutableListOf<OnlineSubtitle>()
        val starts = ITEM_START.findAll(page).toList()

        for (index in starts.indices) {
            val start = starts[index].range.first
            val end = if (index + 1 < starts.size) starts[index + 1].range.first else page.length
            val block = page.substring(start, end)
            val release = extractRelease(block)
            if (release.isBlank()) continue

            var resolvedProviderSeason: Int? = null
            var resolvedProviderEpisode: Int? = null
            var episodeConfirmed = season == null && episode == null

            if (season != null || episode != null) {
                if (episode != null &&
                    (SubtitleResultPolicy.isMultiEpisodeRange(release, season) ||
                        SubtitleResultPolicy.isSeasonPackRelease(release))
                ) {
                    continue
                }
                val releaseEp = SubtitleResultPolicy.parseReleaseEpisode(release)
                if (season != null && releaseEp?.first != null && releaseEp.first != season) continue
                if (episode != null && releaseEp?.second != null && releaseEp.second != episode) continue

                if (season != null && episode != null) {
                    val pageConfirmsSeason = seasonNumber(resultTitle) == season
                    if (isExactEpisode(release, season, episode) ||
                        (pageConfirmsSeason && releaseEp?.first == null && releaseEp?.second == episode)
                    ) {
                        resolvedProviderSeason = season
                        resolvedProviderEpisode = episode
                        episodeConfirmed = true
                    } else if (releaseEp == null) {
                        episodeConfirmed = false
                    } else {
                        continue
                    }
                } else if (episode != null) {
                    if (releaseEp?.second == episode) {
                        resolvedProviderEpisode = episode
                        episodeConfirmed = true
                    } else if (releaseEp == null) {
                        episodeConfirmed = false
                    } else {
                        continue
                    }
                } else if (season != null) {
                    val detectedSeason = releaseEp?.first ?: seasonNumber(resultTitle)
                    if (detectedSeason != null && detectedSeason != season) continue
                    resolvedProviderSeason = detectedSeason
                    episodeConfirmed = detectedSeason == season
                }
            }

            val releaseInfo = listOf(release, extractComment(block))
                .filter(String::isNotBlank).joinToString(" · ").take(500)
            val link = DOWNLOAD_LINK.find(block)?.groupValues?.get(1)
                ?.let(::decodeHtml) ?: continue
            val detailUrl = resolveSiteUrl(link) ?: continue
            val id = detailUrl.substringBefore('?').trimEnd('/').substringAfterLast('/')
            if (!id.matches(Regex("[0-9]{1,16}"))) continue

            val titleStrong = imdbIdentityConfirmed || (parentEvaluation?.isExactOrStrongMatch != false)
            val confidence = if (episodeConfirmed && titleStrong) {
                SubtitleMatchConfidence.CONFIRMED
            } else {
                SubtitleMatchConfidence.POSSIBLE
            }

            val item = OnlineSubtitle(
                fileId = 0L,
                language = languageCode,
                release = releaseInfo.ifBlank { resultTitle },
                downloads = 0,
                format = "srt",
                sourceId = "$languageCode:$id",
                provider = PROVIDER,
                downloadUrl = detailUrl,
                matchScore = parentEvaluation?.score,
                matchConfidence = confidence,
                matchedTitle = cleanMatchedTitle,
                candidateYear = candidateYear,
                seasonNumber = season,
                episodeNumber = episode,
                providerSeasonNumber = resolvedProviderSeason,
                providerEpisodeNumber = resolvedProviderEpisode
            )

            if (episodeConfirmed || (season == null && episode == null)) {
                parsed += item
                if (parsed.size >= MAX_RESULTS) break
            } else {
                unnumberedFallbacks += item
            }
        }

        val selected = if (parsed.isNotEmpty()) parsed else unnumberedFallbacks.take(4)
        return selected.distinctBy { it.sourceId }
    }

    fun download(detailUrl: String): ByteArray {
        val detail = resolveSiteUrl(detailUrl)
            ?: throw SubtitlePipelineException(
                stage = SubtitlePipelineStage.DOWNLOAD,
                code = SubtitleErrorCode.DOWNLOAD_LINK_UNAVAILABLE,
                userMessage = "رابط صفحة الترجمة غير صالح",
                provider = PROVIDER
            )
        val page = getText(detail, BASE)
        val initial = resolveDownloadPageLink(page, detail)
            ?: throw SubtitlePipelineException(
                stage = SubtitlePipelineStage.DOWNLOAD,
                code = SubtitleErrorCode.DOWNLOAD_LINK_UNAVAILABLE,
                userMessage = "رابط التنزيل غير متاح حالياً أو منتهي الصلاحية",
                provider = PROVIDER
            )
        return fetchDownload(initial, detail)
    }

    private fun fetchDownload(initialUrl: String, referer: String): ByteArray {
        var current = initialUrl
        repeat(MAX_REDIRECTS + 1) { hop ->
            val uri = Uri.parse(current)
            require(isAllowedHost(uri.host)) { "نطاق تنزيل SubF2M غير موثوق" }
            val request = Request.Builder().url(current)
                .header("User-Agent", USER_AGENT)
                .header("Accept", "application/zip,application/octet-stream,text/plain,*/*")
                .header("Referer", referer)
                .get().build()
            client.newCall(request).execute().use { response ->
                if (response.code in 300..399) {
                    val location = response.header("Location")
                        ?: throw SubtitlePipelineException(
                            stage = SubtitlePipelineStage.DOWNLOAD,
                            code = SubtitleErrorCode.DOWNLOAD_LINK_UNAVAILABLE,
                            userMessage = "رابط تحويل تنزيل SubF2M غير مكتمل",
                            provider = PROVIDER
                        )
                    val next = response.request.url.resolve(location)
                        ?: throw SubtitlePipelineException(
                            stage = SubtitlePipelineStage.DOWNLOAD,
                            code = SubtitleErrorCode.DOWNLOAD_LINK_UNAVAILABLE,
                            userMessage = "رابط تحويل تنزيل SubF2M غير صالح",
                            provider = PROVIDER
                        )
                    current = next.toString()
                    require(isAllowedHost(next.host)) { "حوّل SubF2M التنزيل إلى نطاق غير موثوق" }
                    require(hop < MAX_REDIRECTS) { "تجاوز تنزيل SubF2M عدد التحويلات المسموح" }
                    return@use
                }
                if (!response.isSuccessful) {
                    throw SubtitleHttpException(
                        response.code,
                        if (response.code in listOf(404, 410)) {
                            "رابط التنزيل غير متاح حالياً أو منتهي الصلاحية"
                        } else {
                            "تعذر تنزيل ترجمة SubF2M (HTTP ${response.code})"
                        }
                    )
                }
                val body = response.body ?: throw SubtitlePipelineException(
                    stage = SubtitlePipelineStage.VALIDATION,
                    code = SubtitleErrorCode.INVALID_RESPONSE_NOT_SUBTITLE,
                    userMessage = "ملف ترجمة SubF2M فارغ",
                    provider = PROVIDER
                )
                if (body.contentLength() > MAX_BYTES) {
                    throw SubtitlePipelineException(
                        stage = SubtitlePipelineStage.VALIDATION,
                        code = SubtitleErrorCode.FILE_TOO_LARGE,
                        userMessage = "حجم ملف الترجمة يتجاوز الحد المسموح",
                        provider = PROVIDER
                    )
                }
                val bytes = body.byteStream().use { input -> readBounded(input, MAX_BYTES) }
                if (bytes.isEmpty()) {
                    throw SubtitlePipelineException(
                        stage = SubtitlePipelineStage.VALIDATION,
                        code = SubtitleErrorCode.INVALID_RESPONSE_NOT_SUBTITLE,
                        userMessage = "ملف ترجمة SubF2M فارغ",
                        provider = PROVIDER
                    )
                }
                val contentType = response.header("Content-Type").orEmpty()
                if (contentType.contains("text/html", true) || looksLikeHtml(bytes)) {
                    throw SubtitlePipelineException(
                        stage = SubtitlePipelineStage.VALIDATION,
                        code = SubtitleErrorCode.INVALID_RESPONSE_NOT_SUBTITLE,
                        userMessage = "أعاد SubF2M صفحة ويب بدلاً من ملف الترجمة",
                        provider = PROVIDER
                    )
                }
                return bytes
            }
        }
        throw SubtitlePipelineException(
            stage = SubtitlePipelineStage.DOWNLOAD,
            code = SubtitleErrorCode.DOWNLOAD_CONNECTION_FAILED,
            userMessage = "تعذر تنزيل ترجمة SubF2M",
            provider = PROVIDER
        )
    }

    private fun getText(url: String, referer: String? = null): String {
        val uri = Uri.parse(url)
        require(uri.scheme == "https" && uri.host == HOST && uri.userInfo == null) {
            "رابط بحث SubF2M غير آمن"
        }
        val request = Request.Builder().url(url)
            .header("User-Agent", USER_AGENT)
            .header("Accept", "text/html,application/xhtml+xml,application/xml;q=0.9,*/*;q=0.8")
            .header("Accept-Language", "en-US,en;q=0.9")
            .header("Upgrade-Insecure-Requests", "1")
            .apply { referer?.let { header("Referer", it) } }
            .get().build()
        client.newCall(request).execute().use { response ->
            if (!response.isSuccessful) throw IOException("تعذر الاتصال بـSubF2M (HTTP ${response.code})")
            val responseBody = response.body ?: return ""
            if (responseBody.contentLength() > MAX_HTML_BYTES) {
                throw SubtitlePipelineException(
                    stage = SubtitlePipelineStage.SEARCH,
                    code = SubtitleErrorCode.PROVIDER_PARSE_FAILED,
                    userMessage = "صفحة SubF2M أكبر من الحد المسموح",
                    provider = PROVIDER
                )
            }
            val bytes = responseBody.byteStream().use { input -> readBounded(input, MAX_HTML_BYTES) }
            return bytes.toString(Charsets.UTF_8)
        }
    }

    private fun readBounded(input: InputStream, maxBytes: Int): ByteArray {
        val output = ByteArrayOutputStream()
        val buffer = ByteArray(8192)
        var total = 0
        var idleReads = 0
        while (true) {
            val count = input.read(buffer)
            if (count < 0) break
            if (count == 0) {
                idleReads++
                if (idleReads >= 8) {
                    throw IOException("SubF2M stream stalled with repeated zero-byte reads")
                }
                continue
            }
            idleReads = 0
            total += count
            if (total > maxBytes) {
                throw SubtitlePipelineException(
                    stage = SubtitlePipelineStage.VALIDATION,
                    code = SubtitleErrorCode.FILE_TOO_LARGE,
                    userMessage = "حجم ملف الترجمة يتجاوز الحد المسموح",
                    provider = PROVIDER
                )
            }
            output.write(buffer, 0, count)
        }
        return output.toByteArray()
    }

    private fun resolveSiteUrl(raw: String, base: String = BASE): String? = runCatching {
        val resolved = java.net.URI(base).resolve(raw)
        if (!resolved.scheme.equals("https", true) || !isAllowedHost(resolved.host) ||
            resolved.rawUserInfo != null || resolved.port !in listOf(-1, 443)
        ) null else resolved.toString()
    }.getOrNull()

    private fun isAllowedHost(host: String?): Boolean =
        host.equals(HOST, true) || host.equals(CDN_HOST, true) ||
            host?.endsWith(".$CDN_HOST", true) == true

    private fun extractRelease(block: String): String {
        val release = SCROLL_LIST.findAll(block).flatMap { list ->
            INNER_LI.findAll(list.groupValues[1]).map { decodeHtml(stripTags(it.groupValues[1])) }
        }.filter(String::isNotBlank).toList()
        return release.joinToString(" · ").take(500)
    }

    private fun extractComment(block: String): String =
        COMMENT.find(block)?.groupValues?.get(1)
            ?.let { decodeHtml(stripTags(it)) }.orEmpty()

    /**
     * Scores candidate titles flexibly using [SubtitleTitleMatcher].
     * Year differences never disqualify a candidate; they only adjust candidate priority.
     * Explicit wrong seasons are still excluded when a specific season was requested.
     */
    private fun evaluateTitleCandidate(
        wanted: String,
        candidate: String,
        year: Int?,
        season: Int?
    ): TitleMatchEvaluation? {
        if (season != null) {
            val parsedSeason = seasonNumber(candidate)
            if (parsedSeason != null && parsedSeason != season) return null
        }
        val candidateYear = YEAR.find(candidate)?.groupValues?.get(1)?.toIntOrNull()
        val strippedCandidate = stripSeasonAndYear(candidate)
        val eval = SubtitleTitleMatcher.evaluate(
            queryTitle = wanted,
            candidateTitle = strippedCandidate,
            queryYear = year,
            candidateYear = candidateYear,
            requestedMediaType = if (season != null) "tv" else "any",
            alternateCandidateTitles = listOf(candidate)
        )
        if (!eval.isAcceptableCandidate) return null
        val seasonMatchBonus = if (season != null && seasonNumber(candidate) == season) 8 else 0
        return eval.copy(score = eval.score + seasonMatchBonus)
    }

    private fun similarTitle(wanted: String, candidate: String): Boolean {
        return SubtitleTitleMatcher.evaluate(
            queryTitle = wanted,
            candidateTitle = candidate
        ).isAcceptableCandidate
    }

    private fun stripSeasonAndYear(value: String): String = decodeHtml(stripTags(value))
        .replace(YEAR, " ")
        .replace(
            Regex("(?i)\\s*[-–—:]?\\s*\\b(?:first|second|third|fourth|fifth|sixth|seventh|eighth|ninth|tenth|eleventh|twelfth|thirteenth|fourteenth|fifteenth|sixteenth|seventeenth|eighteenth|nineteenth|twentieth|\\d+th)\\s+(?:season|series)\\b"),
            " "
        )
        .replace(Regex("(?i)\\s*[-–—:]?\\s*\\b(?:season|series)\\s+0*\\d{1,2}\\b"), " ")
        .replace(Regex("\\s+[-–—:]\\s*$"), "")
        .replace(Regex("\\s+"), " ")
        .trim()

    private fun seasonNumber(value: String): Int? {
        val ordinalIdx = SEASON_ORDINALS.indexOfFirst { ordinal ->
            ordinal.isNotBlank() && Regex("(?i)\\b${ordinal}\\s+season\\b").containsMatchIn(value)
        }.takeIf { it > 0 }
        if (ordinalIdx != null) return ordinalIdx
        return Regex("(?i)\\b(?:season|series|s)\\s*0*(\\d{1,2})\\b").find(value)
            ?.groupValues?.get(1)?.toIntOrNull()
    }

    internal fun isExactEpisode(release: String, season: Int, episode: Int): Boolean {
        val normalized = SubtitleQueryCleaner.normalizeDigits(release)
        val patterns = listOf(
            Regex("(?i)(?:^|(?<![A-Za-z0-9]))s0*$season[ ._-]*e0*$episode(?=$|(?![A-Za-z0-9]))"),
            Regex("(?i)(?:^|(?<![A-Za-z0-9]))0*$season\\s*x\\s*0*$episode(?=$|(?![A-Za-z0-9]))"),
            Regex("(?i)(?:^|(?<![A-Za-z0-9]))season[ ._-]*0*$season[ ._-]*(?:episode|ep\\.?|-)[ ._-]*0*$episode(?=$|(?![A-Za-z0-9]))"),
            Regex("(?:الموسم|موسم|الجزء|جزء|ج)[ ._-]*0*$season[ ._-]*(?:الحلقة|الحلقه|حلقة|حلقه|ح)[ ._-]*0*$episode(?=$|(?![0-9]))")
        )
        return patterns.any { it.containsMatchIn(normalized) } &&
            !SubtitleResultPolicy.isMultiEpisodeRange(normalized, season) &&
            !SubtitleResultPolicy.isSeasonPackRelease(normalized)
    }

    private fun stripTags(value: String): String = TAGS.replace(value, " ")

    @Suppress("DEPRECATION")
    private fun decodeHtml(value: String): String {
        val decoded = runCatching {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.N) {
                Html.fromHtml(value, Html.FROM_HTML_MODE_LEGACY).toString()
            } else {
                Html.fromHtml(value).toString()
            }
        }.getOrElse { value }
        return decoded.replace(Regex("\\s+"), " ").trim()
    }

    private fun looksLikeHtml(bytes: ByteArray): Boolean {
        val sampleLen = minOf(bytes.size, 4096)
        val head = runCatching {
            String(bytes, 0, sampleLen, Charsets.UTF_8)
        }.getOrDefault("")
            .replace("\u0000", "")
            .trimStart('\uFEFF', ' ', '\t', '\n', '\r')
            .lowercase(Locale.ROOT)
        if (head.startsWith("<!doctype") ||
            head.startsWith("<html") ||
            head.startsWith("<head") ||
            head.startsWith("<body") ||
            head.startsWith("<script")
        ) return true
        val looksChallenge = head.contains("just a moment...") ||
            head.contains("cf-browser-verification") ||
            head.contains("enable javascript and cookies") ||
            head.contains("<title>")
        return looksChallenge && !head.contains("-->") && !head.contains("dialogue:")
    }

    companion object {
        const val PROVIDER = "subf2m"

        private fun defaultClient(): OkHttpClient = OkHttpClient.Builder()
            .followRedirects(false)
            .followSslRedirects(false)
            .connectTimeout(12, TimeUnit.SECONDS)
            .readTimeout(20, TimeUnit.SECONDS)
            .callTimeout(35, TimeUnit.SECONDS)
            .build()

        private const val HOST = "subf2m.co"
        private const val CDN_HOST = "isubcdn.com"
        private const val BASE = "https://subf2m.co"
        private const val USER_AGENT = "Mozilla/5.0 (Linux; Android 10) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/120.0.0.0 Mobile Safari/537.36 MalekPlayer"
        private const val MAX_HTML_BYTES = 3 * 1024 * 1024
        private const val MAX_BYTES = 8 * 1024 * 1024
        private const val MAX_TITLE_RESULTS = 5
        private const val MAX_CANDIDATE_PAGES = 15
        private const val MAX_RESULTS = 40
        private const val MAX_REDIRECTS = 5
        private val SEASON_ORDINALS = listOf(
            "", "First", "Second", "Third", "Fourth", "Fifth", "Sixth", "Seventh",
            "Eighth", "Ninth", "Tenth", "Eleventh", "Twelfth", "Thirteenth",
            "Fourteenth", "Fifteenth", "Sixteenth", "Seventeenth", "Eighteenth",
            "Nineteenth", "Twentieth"
        )
        private val TAGS = Regex("(?is)<[^>]+>")
        private val YEAR = Regex("\\((\\d{4})\\)")
        private val IMDB = Regex("(?i)imdb\\.com/title/(tt\\d+)")
        private val PAGE_TITLE = Regex("(?is)<title[^>]*>(.*?)</title>")
        private val TITLE_ANCHOR = Regex("""(?is)<div\b[^>]*class=['"]title['"][^>]*>\s*<a\b[^>]*href=['"](/subtitles/[^'"]+)['"][^>]*>(.*?)</a>""")
        private val ITEM_START = Regex("(?is)<li\\b[^>]*class=['\"][^'\"]*\\bitem\\b[^'\"]*['\"][^>]*>")
        private val SCROLL_LIST = Regex("(?is)<ul[^>]*class=['\"][^'\"]*\\bscrolllist\\b[^'\"]*['\"][^>]*>(.*?)</ul>")
        private val INNER_LI = Regex("(?is)<li[^>]*>(.*?)</li>")
        private val COMMENT = Regex("(?is)<div[^>]*class=['\"][^'\"]*\\bcomment-col\\b[^'\"]*['\"][^>]*>.*?<p[^>]*>(.*?)</p>")
        private val DOWNLOAD_LINK = Regex("""(?is)<a\b(?=[^>]*class=['"][^'"]*\bdownload\b)(?=[^>]*href=['"]([^'"]+)['"])[^>]*>""")
        private val DOWNLOAD_BUTTON = Regex("""(?is)<a\b(?=[^>]*id=['"]downloadButton['"])(?=[^>]*href=['"]([^'"]+)['"])[^>]*>""")
        private val DOWNLOAD_HREF = Regex("""(?is)<a\b(?=[^>]*href=['"]([^'"]*/download[^'"]*)['"])[^>]*>""")
        private val DOWNLOAD_FORM = Regex("""(?is)<form\b(?=[^>]*action=['"]([^'"]*/download[^'"]*)['"])[^>]*>""")
        private val DOWNLOAD_CDN_URL = Regex("""(?is)(?:href|data-url|data-href)=['"](https://isubcdn\.com/[^'"]+)['"]""")
    }
}
