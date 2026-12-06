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
        Regex("""(?i)(?:^|[ ._\-])S(\d{1,2})[ ._\-]*E(\d{1,3})(?:[ ._\-]*(?:E|-)\d{1,3})?(?:\b|$)"""),
        Regex("""(?i)(?:^|[ ._\-])(\d{1,2})x(\d{1,3})(?:-\d{1,3})?(?:\b|$)"""),
        Regex("""(?i)(?:^|[ ._\-])Season[ ._\-]*(\d{1,2})[ ._\-]*(?:Episode|Ep|E)[ ._\-]*(\d{1,3})(?:\b|$)"""),
        Regex("""(?:^|[ ._،\-])(?:الموسم|موسم)\s*(\d{1,2})[\s._،\-]*(?:الحلقة|الحلقه|حلقة|حلقه|ح)\s*(\d{1,3})(?=$|[\s._،\-()\[\]])""")
    )
    private val yearPattern = Regex("""(?:^|[ ._()\-])(19\d{2}|20(?:0\d|1\d|2\d|3\d))(?=$|[ ._()\-])""")
    private val releaseBoundary = Regex(
        """(?i)(?:^|[ ._\-])(?:480p|576p|720p|1080p|1440p|2160p|4k|8k|x264|x265|h\.?264|h\.?265|hevc|avc|10bit|8bit|av1|web[ ._-]?dl|web[ ._-]?rip|blu[ ._-]?ray|brrip|bdrip|hdrip|hdtv|dvdrip|aac(?:\s*\d(?:\s+\d)?(?:ch)?)?|ddp?(?:\s*\d(?:\s+\d)?)?(?:ch)?|eac3|ac3|atmos|dts(?:-hd)?|truehd|proper|repack|limited|internal|extended|remux|hdr10\+?|dolby[ ._-]?vision|\[.*?\])(?=$|[ ._\-])"""
    )
    private val knownExtension = Regex("""(?i)\.(mkv|mp4|avi|mov|wmv|flv|webm|m4v|ts|mpeg|mpg|3gp|ogv|srt|ass|ssa|vtt)$""")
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
        val fullNormalizedInput = input

        var season: Int? = null
        var episode: Int? = null
        var postEpisodeTail = ""
        for (pattern in episodePatterns) {
            val match = pattern.find(input) ?: continue
            season = match.groupValues[1].toIntOrNull()
            episode = match.groupValues[2].toIntOrNull()
            postEpisodeTail = input.substring(match.range.last + 1).trim()
            val prefix = input.substring(0, match.range.first).trim()
            if (prefix.isNotBlank()) {
                input = prefix
            }
            break
        }

        val yearMatches = yearPattern.findAll(input).toList()
        val chosenYearMatch = if (yearMatches.size > 1) {
            // If title starts with a numeric title like "1917 (2019)" or "2001 A Space Odyssey 1968",
            // prefer the later release year so the leading title number is preserved.
            yearMatches.last()
        } else {
            yearMatches.firstOrNull { m ->
                val stripped = (input.substring(0, m.range.first) + input.substring(m.range.last + 1)).trim()
                stripped.isNotBlank()
            }
        }

        var year = chosenYearMatch?.groupValues?.getOrNull(1)?.toIntOrNull()
        if (chosenYearMatch != null) {
            input = (input.substring(0, chosenYearMatch.range.first) +
                input.substring(chosenYearMatch.range.last + 1)).trim()
        } else if (postEpisodeTail.isNotEmpty()) {
            val tailWithoutNoise = releaseBoundary.find(postEpisodeTail)
                ?.let { postEpisodeTail.substring(0, it.range.first).trim() }
                ?: postEpisodeTail
            year = yearPattern.find(tailWithoutNoise)?.groupValues?.getOrNull(1)?.toIntOrNull()
        } else if (season == null && fullNormalizedInput.isNotEmpty()) {
            year = null
        }

        val release = releaseBoundary.find(input)
        if (release != null) input = input.substring(0, release.range.first).trim()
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
        val normalizedBase = normalizeDigits(base)
        val containsEpisode = Regex(
            """(?i)(?:^|\b)S\d{1,2}[ ._\-]*E\d{1,3}(?:\b|$)|\b\d{1,2}x\d{1,3}\b|\bSeason[ ._\-]*\d{1,2}[ ._\-]*(?:Episode|Ep|E)[ ._\-]*\d{1,3}\b"""
        ).containsMatchIn(normalizedBase)
        return if (containsEpisode) base
        else base + " S%02dE%02d".format(Locale.ROOT, season, episode)
    }

    /** Converts Arabic-Indic and Persian numerals to ASCII for reliable parsing and provider queries. */
    fun normalizeDigits(value: String): String = SubtitleTitleMatcher.normalizeDigits(value)

    fun normalizeLanguage(code: String): String {
        val normalized = code.trim().lowercase(Locale.ROOT)
        return when {
            normalized in setOf("ar", "ara", "arabic", "عربي", "العربية", "عربى") ||
                normalized.startsWith("ar-") || normalized.startsWith("ar_") -> "ar"
            normalized in setOf("en", "eng", "english", "انجليزي", "إنجليزي") ||
                normalized.startsWith("en-") || normalized.startsWith("en_") -> "en"
            else -> normalized
        }
    }
}
