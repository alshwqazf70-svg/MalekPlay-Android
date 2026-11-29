package com.malekplay.network

import android.content.Context
import androidx.media3.common.Format
import androidx.media3.common.MimeTypes
import androidx.media3.extractor.text.CuesWithTiming
import androidx.media3.extractor.text.DefaultSubtitleParserFactory
import androidx.media3.extractor.text.SubtitleParser
import androidx.test.core.app.ApplicationProvider
import java.io.ByteArrayOutputStream
import java.io.File
import java.nio.charset.Charset
import java.nio.charset.StandardCharsets
import java.util.zip.GZIPOutputStream
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream
import kotlinx.coroutines.runBlocking
import okhttp3.Interceptor
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Protocol
import okhttp3.Response
import okhttp3.ResponseBody.Companion.toResponseBody
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [29])
class SubtitlePipelineComprehensiveRegressionTest {

    private lateinit var context: Context

    @Before
    fun setUp() {
        context = ApplicationProvider.getApplicationContext()
        File(context.cacheDir, "online-subtitles").deleteRecursively()
    }

    @Test
    fun flexibleTitleMatcherHandlesAliasesPunctuationArabicSequelsAndOptionalYear() {
        // Punctuation & colons
        val spiderMan = SubtitleTitleMatcher.evaluate(
            queryTitle = "Spider Man Across the Spider Verse",
            candidateTitle = "Spider-Man: Across the Spider-Verse",
            queryYear = 2023,
            candidateYear = 2023
        )
        assertTrue(spiderMan.isExactOrStrongMatch)
        assertEquals(SubtitleMatchConfidence.CONFIRMED, spiderMan.confidence)

        // Known alternate / alias titles
        val avatarAlias = SubtitleTitleMatcher.evaluate(
            queryTitle = "Avatar: The Last Airbender",
            candidateTitle = "Avatar: The Legend of Aang",
            queryYear = 2005,
            candidateYear = 2006
        )
        assertTrue(avatarAlias.isExactOrStrongMatch)

        val moneyHeistAlias = SubtitleTitleMatcher.evaluate(
            queryTitle = "Money Heist",
            candidateTitle = "La Casa de Papel",
            queryYear = 2017,
            candidateYear = 2017
        )
        assertTrue(moneyHeistAlias.isExactOrStrongMatch)

        // Year difference is a tie-breaker, NOT a hard disqualifier
        val yearMatch = SubtitleTitleMatcher.evaluate("Chernobyl", "Chernobyl", 2019, 2019)
        val yearOffByTwo = SubtitleTitleMatcher.evaluate("Chernobyl", "Chernobyl", 2019, 2021)
        assertTrue(yearOffByTwo.isAcceptableCandidate)
        assertTrue(yearMatch.score > yearOffByTwo.score)

        // Sequel protection prevents Dune (Part 1) from matching Dune: Part Two
        val sequelConflict = SubtitleTitleMatcher.evaluate("Dune", "Dune: Part Two", 2021, 2024)
        assertFalse(sequelConflict.isAcceptableCandidate)

        // Arabic normalization (hamza, alef maqsura, ta marbuta, definite article)
        val arabicMatch = SubtitleTitleMatcher.evaluate("الكبير اوي", "الكبير أوي")
        assertTrue(arabicMatch.isExactOrStrongMatch)

        // Arabic filename cleaner with Arabic season/episode words
        val arabicClean = SubtitleQueryCleaner.clean("مسلسل الحشاشين الموسم ١ الحلقة ٥ 1080p.mkv")
        assertEquals("مسلسل الحشاشين", arabicClean.title)
        assertEquals(1, arabicClean.season)
        assertEquals(5, arabicClean.episode)
    }

    @Test
    fun subdlTitleSearchUsesDocumentedNumericSeasonAndEpisodeParameters() {
        var capturedUrl: okhttp3.HttpUrl? = null
        val repo = createMockedRepository(
            NetworkCredentialVault(context),
            subdlApiKey = "test-subdl-key"
        ) { request ->
            capturedUrl = request.url
            val response = """
                {
                  "status": true,
                  "results": [
                    {"sd_id": 501, "name": "Avatar: The Last Airbender", "original_name": "Avatar: The Last Airbender", "year": 2005, "type": "tv", "imdb_id": "tt0417299"}
                  ],
                  "subtitles": [
                    {"url": "/subtitle/avatar-s01e05-ar.zip", "release_name": "Avatar.The.Last.Airbender.S01E05.1080p", "language": "AR", "format": "srt", "season": 1, "episode": 5},
                    {"url": "/subtitle/avatar-s01e05-en.zip", "release_name": "Avatar.The.Last.Airbender.S01E05.1080p", "language": "EN", "format": "srt", "season": 1, "episode": 5}
                  ]
                }
            """.trimIndent()
            textResponse(request, response, "application/json")
        }

        val results = repo.searchAutomatic("Avatar The Last Airbender", "ar,en", 1, 5)
        val requestUrl = requireNotNull(capturedUrl)
        assertEquals("/api/v1/subtitles", requestUrl.encodedPath)
        assertEquals("tv", requestUrl.queryParameter("type"))
        assertEquals("1", requestUrl.queryParameter("season_number"))
        assertEquals("5", requestUrl.queryParameter("episode_number"))
        assertNull(requestUrl.queryParameter("season"))
        assertNull(requestUrl.queryParameter("episode"))
        assertEquals(2, results.size)
        assertTrue(results.all { it.providerSeasonNumber == 1 && it.providerEpisodeNumber == 5 })
    }

    @Test
    fun subdlFollowsUpStrongerSecondCandidateWhenFirstResultIsWrongMovie() {
        val vault = NetworkCredentialVault(context)

        val repo = createMockedRepository(vault, subdlApiKey = "test-subdl-key") { request ->
            val url = request.url
            when {
                url.host == "api.subdl.com" && url.queryParameter("sd_id") == "202402" -> {
                    val followUpJson = """
                        {
                          "status": true,
                          "results": [
                            {"sd_id": 202402, "name": "Dune: Part Two", "year": 2024, "type": "movie", "imdb_id": "tt15239678"}
                          ],
                          "subtitles": [
                            {"url": "/subtitle/dune2-ar.zip", "release_name": "Dune.Part.Two.2024.1080p.Arabic", "language": "AR", "format": "srt", "downloads": 420},
                            {"url": "/subtitle/dune2-en.zip", "release_name": "Dune.Part.Two.2024.1080p.English", "language": "EN", "format": "srt", "downloads": 610}
                          ]
                        }
                    """.trimIndent()
                    textResponse(request, followUpJson, "application/json")
                }
                url.host == "api.subdl.com" -> {
                    // results[0] is Dune (2021) — wrong sequel! results[1] is Dune: Part Two (2024)!
                    val initialJson = """
                        {
                          "status": true,
                          "results": [
                            {"sd_id": 202101, "name": "Dune", "year": 2021, "type": "movie", "imdb_id": "tt1160419"},
                            {"sd_id": 202402, "name": "Dune: Part Two", "year": 2024, "type": "movie", "imdb_id": "tt15239678"}
                          ],
                          "subtitles": [
                            {"url": "/subtitle/dune1-wrong.zip", "release_name": "Dune.2021.1080p.Arabic", "language": "AR", "format": "srt", "downloads": 999}
                          ]
                        }
                    """.trimIndent()
                    textResponse(request, initialJson, "application/json")
                }
                else -> notFoundResponse(request)
            }
        }

        val results = repo.searchAutomatic("Dune.Part.Two.2024.1080p.WEB-DL.mkv", "ar,en", null, null)
        assertEquals(2, results.size)
        assertTrue(results.none { it.sourceId.contains("dune1-wrong") })
        assertEquals("/subtitle/dune2-ar.zip", results.first().sourceId)
    }

    @Test
    fun fallsBackToSubf2mAndPublicProviderWhenSubdlOnlyHasWrongEpisodesAndSupportsEpisodeOnlyQueries() {
        val vault = NetworkCredentialVault(context)

        val repo = createMockedRepository(vault, subdlApiKey = "test-subdl-key") { request ->
            val url = request.url.toString()
            when {
                url.startsWith("https://api.subdl.com/api/v1/subtitles") -> {
                    // SubDL returns S01E01 in both AR and EN even though S01E05 was requested!
                    // Previously, raw language check saw {"ar","en"} and skipped backup providers,
                    // then rankAndFilter dropped S01E01, leaving 0 results!
                    val wrongEpJson = """
                        {
                          "status": true,
                          "results": [{"sd_id": 99, "name": "Severance", "year": 2022, "type": "tv"}],
                          "subtitles": [
                            {"url": "/sub/s01e01-ar.zip", "release_name": "Severance.S01E01.WEBRip", "language": "AR", "format": "srt", "season": 1, "episode": 1},
                            {"url": "/sub/s01e01-en.zip", "release_name": "Severance.S01E01.WEBRip", "language": "EN", "format": "srt", "season": 1, "episode": 1}
                          ]
                        }
                    """.trimIndent()
                    textResponse(request, wrongEpJson, "application/json")
                }
                url.startsWith("https://subtitles.website/strapi/api/search/subtitles") -> {
                    val publicJson = """
                        {
                          "data": [
                            {
                              "id": "pub-sev-e05-ar",
                              "film_title": "Severance",
                              "release": "Severance.S01E05.1080p.ATVP.WEB-DL",
                              "language": {"code": "ar"},
                              "format": "srt",
                              "downloads": 88
                            }
                          ]
                        }
                    """.trimIndent()
                    textResponse(request, publicJson, "application/json")
                }
                else -> notFoundResponse(request)
            }
        }

        // Also test episode-only query (season = null, episode = 5) which previously threw IllegalArgumentException!
        val episodeOnlyResults = repo.searchAutomatic("Severance", "ar", null, 5)
        assertEquals(1, episodeOnlyResults.size)
        assertEquals("pub-sev-e05-ar", episodeOnlyResults.single().sourceId)
        assertEquals(5, episodeOnlyResults.single().episodeNumber)
    }

    @Test
    fun rejectsTruncatedUtf8ArabicWithoutFallingBackToWindows1256Mojibake() = runBlocking {
        val validArabicSrt = (
            "1\n" +
                "00:00:01,000 --> 00:00:04,000\n" +
                "هذه ترجمة عربية صحيحة بالكامل بدون أي تلف في الحروف\n"
            ).toByteArray(StandardCharsets.UTF_8)
        // Chop right inside the last multi-byte UTF-8 Arabic letter (0xD9 without trailing byte)!
        val lastLeadIndex = validArabicSrt.indices.last { (validArabicSrt[it].toInt() and 0xE0) == 0xC0 }
        val truncatedUtf8 = validArabicSrt.copyOf(lastLeadIndex + 1)

        val repo = createMockedRepository(NetworkCredentialVault(context)) { request ->
            binaryResponse(request, truncatedUtf8, "text/plain")
        }

        val sub = OnlineSubtitle(0L, "ar", "Truncated.Arabic.SRT", 10, "srt", "/sub/trunc", "subdl")
        val err = runCatching { repo.download(sub) }.exceptionOrNull()
        assertNotNull("Truncated UTF-8 Arabic file must be rejected cleanly, not decoded as Windows-1256 mojibake", err)
        assertTrue(err is SubtitlePipelineException)
        assertEquals(SubtitleErrorCode.ENCODING_TRUNCATED_OR_CORRUPT, (err as SubtitlePipelineException).code)
    }

    @Test
    fun multiEpisodeZipSelectsRequestedEpisodeRejectsWrongOnlyZipBlocksZipSlipAndCorruptGzip() = runBlocking {
        val ep1Srt = "1\n00:00:01,000 --> 00:00:03,000\nEpisode One Dialogue\n".toByteArray(StandardCharsets.UTF_8)
        val ep5ArSrt = "1\n00:00:02,000 --> 00:00:05,000\nحوار الحلقة الخامسة الصحيح\n".toByteArray(Charset.forName("windows-1256"))
        val zipSlipAttempt = "1\n00:00:01,000 --> 00:00:02,000\nEvil traversal\n".toByteArray(StandardCharsets.UTF_8)

        val seasonZip = createZip(
            "../../outside-cache.srt" to zipSlipAttempt,
            "Show.S01E01.Arabic.srt" to ep1Srt,
            "Show.S01E05.Arabic.srt" to ep5ArSrt
        )
        val wrongOnlyZip = createZip(
            "Show.S01E01.Arabic.srt" to ep1Srt,
            "Show.S01E02.Arabic.srt" to ep1Srt
        )
        val validGzip = ByteArrayOutputStream().also { out ->
            GZIPOutputStream(out).use { gz -> gz.write(ep1Srt) }
        }.toByteArray()
        val truncatedGzip = validGzip.copyOf(validGzip.size / 2)

        val repo = createMockedRepository(NetworkCredentialVault(context)) { request ->
            when (request.url.encodedPath) {
                "/sub/season-pack.zip" -> binaryResponse(request, seasonZip, "application/zip")
                "/sub/wrong-ep.zip" -> binaryResponse(request, wrongOnlyZip, "application/zip")
                "/sub/trunc.gz" -> binaryResponse(request, truncatedGzip, "application/x-gzip")
                else -> notFoundResponse(request)
            }
        }

        // 1. Multi-episode ZIP extracts Episode 5 and ignores Zip Slip entry
        val ep5Sub = OnlineSubtitle(
            fileId = 0L,
            language = "ar",
            release = "Show.S01E05",
            downloads = 50,
            format = "srt",
            sourceId = "/sub/season-pack.zip",
            provider = "subdl",
            seasonNumber = 1,
            episodeNumber = 5
        )
        val extractedFile = File(requireNotNull(repo.download(ep5Sub).path))
        assertTrue(extractedFile.exists())
        assertFalse(File(context.cacheDir, "outside-cache.srt").exists())
        val extractedText = extractedFile.readText(StandardCharsets.UTF_8)
        assertTrue(extractedText.contains("حوار الحلقة الخامسة الصحيح"))

        // 2. ZIP containing ONLY episodes 1 & 2 is rejected when episode 5 was requested
        val wrongSub = ep5Sub.copy(sourceId = "/sub/wrong-ep.zip")
        val wrongErr = runCatching { repo.download(wrongSub) }.exceptionOrNull()
        assertNotNull(wrongErr)
        assertTrue(wrongErr is SubtitlePipelineException)

        // 3. Truncated GZIP is rejected with ARCHIVE_EMPTY_OR_CORRUPT
        val gzipSub = ep5Sub.copy(sourceId = "/sub/trunc.gz", seasonNumber = null, episodeNumber = null)
        val gzipErr = runCatching { repo.download(gzipSub) }.exceptionOrNull()
        assertNotNull(gzipErr)
        assertTrue(gzipErr is SubtitlePipelineException)
        assertEquals(SubtitleErrorCode.ARCHIVE_EMPTY_OR_CORRUPT, (gzipErr as SubtitlePipelineException).code)
    }

    @Test
    fun downloadedSubtitlesParseCleanlyThroughRealMedia3SubtitleParsers() = runBlocking {
        // SRT with RTL bidi marks on cue index & non-standard 1-digit hour/minute/millis timestamps
        val quirkyArabicSrt = (
            "\u200E١\u200F\r\n" +
                "\u200E0:1:2.5 --> 0:1:5.25\u200F\r\n" +
                "مرحباً بكم في المشغل!\r\n\r\n" +
                "2\r\n" +
                "00:01:06,000 --> 00:01:09,500\r\n" +
                "السطر الثاني يعمل بدقة\r\n"
            ).toByteArray(StandardCharsets.UTF_8)

        val vttBytes = (
            "WEBVTT\n\n" +
                "00:00:02.000 --> 00:00:04.500\n" +
                "ترجمة WebVTT جاهزة للعرض\n"
            ).toByteArray(StandardCharsets.UTF_8)

        val assBytes = (
            "[Script Info]\n" +
                "Title: Media3 ASS Verification\n" +
                "ScriptType: v4.00+\n\n" +
                "[V4+ Styles]\n" +
                "Format: Name, Fontname, Fontsize, PrimaryColour, SecondaryColour, OutlineColour, BackColour, Bold, Italic, Underline, StrikeOut, ScaleX, ScaleY, Spacing, Angle, BorderStyle, Outline, Shadow, Alignment, MarginL, MarginR, MarginV, Encoding\n" +
                "Style: Default,Arial,20,&H00FFFFFF,&H000000FF,&H00000000,&H00000000,0,0,0,0,100,100,0,0,1,2,2,2,10,10,10,1\n\n" +
                "[Events]\n" +
                "Format: Layer, Start, End, Style, Name, MarginL, MarginR, MarginV, Effect, Text\n" +
                "Dialogue: 0,0:00:03.00,0:00:06.00,Default,,0,0,0,,{\\an8}ترجمة ASS احترافية\n"
            ).toByteArray(StandardCharsets.UTF_8)

        val repo = createMockedRepository(NetworkCredentialVault(context)) { request ->
            when (request.url.encodedPath) {
                "/sub/media3.srt" -> binaryResponse(request, quirkyArabicSrt, "text/plain")
                "/sub/media3.vtt" -> binaryResponse(request, vttBytes, "text/vtt")
                "/sub/media3.ass" -> binaryResponse(request, assBytes, "text/plain")
                else -> notFoundResponse(request)
            }
        }

        val parserFactory = DefaultSubtitleParserFactory()

        // Verify Media3 SubripParser on normalized SRT
        val srtFile = File(requireNotNull(repo.download(
            OnlineSubtitle(0L, "ar", "Test.SRT", 10, "srt", "/sub/media3.srt", "subdl")
        ).path))
        val srtCues = parseWithMedia3(parserFactory, MimeTypes.APPLICATION_SUBRIP, srtFile.readBytes())
        assertEquals("Media3 SubripParser must parse both normalized SRT cues", 2, srtCues.size)
        assertTrue(srtCues[0].cues.single().text.toString().contains("مرحباً بكم في المشغل!"))
        assertEquals(62_500_000L, srtCues[0].startTimeUs)
        assertEquals(2_750_000L, srtCues[0].durationUs)

        // Verify Media3 WebvttParser on normalized VTT
        val vttFile = File(requireNotNull(repo.download(
            OnlineSubtitle(0L, "ar", "Test.VTT", 10, "vtt", "/sub/media3.vtt", "subdl")
        ).path))
        val vttCues = parseWithMedia3(parserFactory, MimeTypes.TEXT_VTT, vttFile.readBytes())
        assertEquals(1, vttCues.size)
        assertTrue(vttCues[0].cues.single().text.toString().contains("ترجمة WebVTT جاهزة للعرض"))

        // Verify Media3 SsaParser on normalized ASS
        val assFile = File(requireNotNull(repo.download(
            OnlineSubtitle(0L, "ar", "Test.ASS", 10, "ass", "/sub/media3.ass", "subdl")
        ).path))
        val assCues = parseWithMedia3(parserFactory, MimeTypes.TEXT_SSA, assFile.readBytes())
        assertEquals(1, assCues.size)
        assertTrue(assCues[0].cues.single().text.toString().contains("ترجمة ASS احترافية"))
    }

    private fun parseWithMedia3(
        factory: DefaultSubtitleParserFactory,
        mimeType: String,
        fileBytes: ByteArray
    ): List<CuesWithTiming> {
        val format = Format.Builder().setSampleMimeType(mimeType).build()
        val parser = factory.create(format)
        val emitted = mutableListOf<CuesWithTiming>()
        // Strip leading UTF-8 BOM if present, matching Media3 SubtitleExtractor behavior when needed
        val offset = if (fileBytes.size >= 3 &&
            fileBytes[0] == 0xEF.toByte() &&
            fileBytes[1] == 0xBB.toByte() &&
            fileBytes[2] == 0xBF.toByte()
        ) 3 else 0
        parser.parse(fileBytes, offset, fileBytes.size - offset, SubtitleParser.OutputOptions.allCues()) { cue ->
            if (cue.cues.isNotEmpty()) emitted += cue
        }
        return emitted
    }

    private fun createMockedRepository(
        vault: NetworkCredentialVault,
        subdlApiKey: String? = null,
        handler: (okhttp3.Request) -> Response
    ): OnlineSubtitleRepository {
        val client = OkHttpClient.Builder()
            .followRedirects(false)
            .followSslRedirects(false)
            .addInterceptor(Interceptor { chain -> handler(chain.request()) })
            .build()
        return OnlineSubtitleRepository(
            context = context,
            vault = vault,
            client = client,
            subf2mProvider = Subf2mSubtitleProvider(client),
            credentialOverride = { slot ->
                if (slot == "subdl_api_key" && !subdlApiKey.isNullOrBlank()) {
                    subdlApiKey to "api-key"
                } else {
                    null
                }
            }
        )
    }

    private fun textResponse(request: okhttp3.Request, body: String, mime: String): Response =
        Response.Builder()
            .request(request)
            .protocol(Protocol.HTTP_1_1)
            .code(200)
            .message("OK")
            .header("Content-Type", mime)
            .body(body.toResponseBody(mime.toMediaType()))
            .build()

    private fun binaryResponse(request: okhttp3.Request, bytes: ByteArray, mime: String): Response =
        Response.Builder()
            .request(request)
            .protocol(Protocol.HTTP_1_1)
            .code(200)
            .message("OK")
            .header("Content-Type", mime)
            .body(bytes.toResponseBody(mime.toMediaType()))
            .build()

    private fun notFoundResponse(request: okhttp3.Request): Response =
        Response.Builder()
            .request(request)
            .protocol(Protocol.HTTP_1_1)
            .code(404)
            .message("Not Found")
            .body("{}".toResponseBody("application/json".toMediaType()))
            .build()

    private fun createZip(vararg entries: Pair<String, ByteArray>): ByteArray {
        val out = ByteArrayOutputStream()
        ZipOutputStream(out).use { zip ->
            for ((name, data) in entries) {
                zip.putNextEntry(ZipEntry(name))
                zip.write(data)
                zip.closeEntry()
            }
        }
        return out.toByteArray()
    }
}
