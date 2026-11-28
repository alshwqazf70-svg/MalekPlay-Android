package com.malekplay.network

import java.util.Locale

data class CleanSubtitleQuery(
    val title: String,
    val year: Int? = null,
    val season: Int? = null,
    val episode: Int? = null
)

/** Pure filename parser shared by the player and every online subtitle provider. */
object SubtitleQueryCleaner {
    private val episodePatterns = listOf(
        Regex("""(?i)(?:^|[ ._\-])S(\d{1,2})[ ._\-]*E(\d{1,3})(?:\b|$)"""),
        Regex("""(?i)(?:^|[ ._\-])(\d{1,2})\s*x\s*(\d{1,3})(?:\b|$)"""),
        Regex("""(?i)(?:^|[ ._\-])Season[ ._\-]*(\d{1,2})[ ._\-]*(?:Episode|Ep\.?)[ ._\-]*(\d{1,3})(?:\b|$)"""),
        Regex("""(?:^|[ ._\-])(?:الموسم|موسم|الجزء|جزء|ج)[ ._\-]*(\d{1,2})[ ._\-]*(?:الحلقة|الحلقه|حلقة|حلقه|ح)[ ._\-]*(\d{1,3})(?:\b|$)""")
    )
    private val episodeOnlyPattern = Regex(
        """(?i)(?:^|[ ._\-])(?:(?:Episode|Ep\.?)[ ._\-]*(\d{1,3})|(?:الحلقة|الحلقه|حلقة|حلقه)[ ._\-]*(\d{1,3}))(?:\b|$)"""
    )
    private val seasonOnlyPattern = Regex(
        """(?i)(?:^|[ ._\-])(?:Season[ ._\-]*(\d{1,2})|(?:الموسم|موسم)[ ._\-]*(\d{1,2}))(?:\b|$)"""
    )
    private val yearPattern = Regex("""(?:^|[ ._()\-])(19\d{2}|20(?:0\d|1\d|2\d|3\d))(?=$|[ ._()\-])""")
    private val releaseBoundary = Regex(
        """(?i)(?:^|[ ._\-])(?:480p|576p|720p|1080p|1440p|2160p|4k|8k|x264|x265|h\.?264|h\.?265|hevc|avc|10bit|8bit|av1|web[ ._-]?dl|web[ ._-]?rip|blu[ ._-]?ray|brrip|bdrip|hdrip|hdtv|dvdrip|aac(?:\s*\d(?:\s+\d)?(?:ch)?)?|ddp?(?:\s*\d(?:\s+\d)?)?(?:ch)?|eac3|ac3|atmos|dts(?:-hd)?|truehd|proper|repack|limited|internal|extended|remux|hdr10\+?|dolby[ ._-]?vision|\[.*?\])(?=$|[ ._\-])"""
    )
    private val knownExtension = Regex("""(?i)\.(mkv|mp4|avi|mov|wmv|flv|webm|m4v|ts|m2ts|mpeg|mpg|3gp|ogv|srt|ass|ssa|vtt)$""")
    private val trailingReleaseGroup = Regex("""-\s*[A-Z0-9]{2,14}$""")
    private val trailingKnownReleaseGroup = Regex(
        """(?i)(?:\s+|-)(?:Pahe|GalaxyRG|NTb|MeGusta|YIFY|YTS|RARBG|FGT|EVO|KILLERS|DEFLATE|PSA|AMZN|NTG|ION10|SPARKS)$"""
    )

    fun clean(raw: String): CleanSubtitleQuery {
        val segment = normalizeDigits(raw).substringAfterLast('/').substringAfterLast('\\').trim()
        var input = knownExtension.replace(segment, "")
            .replace(Regex("""[._]+"""), " ")
            .replace(Regex("""\s+"""), " ")
            .trim()
        if (input.isBlank()) return CleanSubtitleQuery("")

        var season: Int? = null
        var episode: Int? = null
        for (pattern in episodePatterns) {
            val match = pattern.find(input) ?: continue
            season = match.groupValues[1].toIntOrNull()
            episode = match.groupValues[2].toIntOrNull()
            val head = input.substring(0, match.range.first).trim()
            input = if (head.any { it.isLetterOrDigit() }) {
                head
            } else {
                input.removeRange(match.range).trim()
            }
            break
        }

        if (season == null && episode == null) {
            val epMatch = episodeOnlyPattern.find(input)
            val seMatch = seasonOnlyPattern.find(input)
            var earliestCut: Int? = null
            if (epMatch != null) {
                episode = epMatch.groupValues[1].ifEmpty { epMatch.groupValues[2] }.toIntOrNull()
                earliestCut = epMatch.range.first
            }
            if (seMatch != null) {
                season = seMatch.groupValues[1].ifEmpty { seMatch.groupValues[2] }.toIntOrNull()
                earliestCut = if (earliestCut == null) seMatch.range.first else minOf(earliestCut, seMatch.range.first)
            }
            if (earliestCut != null) {
                val head = input.substring(0, earliestCut).trim()
                if (head.any { it.isLetterOrDigit() }) {
                    input = head
                }
            }
        }

        val release = releaseBoundary.find(input)
        if (release != null) {
            val head = input.substring(0, release.range.first).trim()
            if (head.isNotEmpty()) input = head
        }

        val yearMatch = yearPattern.findAll(input).lastOrNull()
        val leadingBeforeYear = yearMatch?.let { input.substring(0, it.range.first) }.orEmpty()
        val hasTitleBeforeYear = leadingBeforeYear.any { it.isLetterOrDigit() }
        val year = if (yearMatch != null && hasTitleBeforeYear) {
            yearMatch.groupValues.getOrNull(1)?.toIntOrNull()
        } else {
            null
        }
        if (yearMatch != null && hasTitleBeforeYear) {
            input = (leadingBeforeYear + " " + input.substring(yearMatch.range.last + 1)).trim()
        }

        input = trailingKnownReleaseGroup.replace(trailingReleaseGroup.replace(input, ""), "")
            .replace(Regex("""\s*[-–—]\s*$"""), "")
            .replace(Regex("""\s+"""), " ")
            .trim(' ', '.', '_', '-', '[', ']', '(', ')')
        return CleanSubtitleQuery(input, year, season, episode)
    }

    /** Appends one episode suffix only when the title does not already contain it. */
    fun appendEpisodeIfMissing(title: String, season: Int?, episode: Int?): String {
        val base = title.trim()
        if (season == null || episode == null) return base
        val normalized = normalizeDigits(base)
        val containsEpisode = Regex(
            """(?i)(?:^|\b)S\d{1,2}[ ._\-]*E\d{1,3}(?:\b|$)|\b\d{1,2}\s*x\s*\d{1,3}\b|\bSeason\s*\d{1,2}\s*(?:Episode|Ep\.?)\s*\d{1,3}\b"""
        ).containsMatchIn(normalized)
        return if (containsEpisode) base
        else base + " S%02dE%02d".format(Locale.ROOT, season, episode)
    }

    /** Converts Arabic-Indic and Persian numerals to ASCII for reliable parsing and provider queries. */
    fun normalizeDigits(value: String): String = buildString(value.length) {
        value.forEach { character ->
            append(when (character) {
                in '٠'..'٩' -> ('0'.code + character.code - '٠'.code).toChar()
                in '۰'..'۹' -> ('0'.code + character.code - '۰'.code).toChar()
                else -> character
            })
        }
    }

    fun normalizeLanguage(code: String): String = when (code.trim().lowercase(Locale.ROOT)) {
        "ar", "ara", "arabic", "العربية", "عربي" -> "ar"
        "en", "eng", "english", "الإنجليزية", "انجليزي" -> "en"
        "fr", "fre", "fra", "french" -> "fr"
        "es", "spa", "spanish" -> "es"
        "tr", "tur", "turkish" -> "tr"
        "de", "ger", "deu", "german" -> "de"
        else -> code.trim().lowercase(Locale.ROOT)
    }
}
