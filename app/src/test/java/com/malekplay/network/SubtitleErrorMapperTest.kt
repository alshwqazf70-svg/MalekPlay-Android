package com.malekplay.network

import android.content.Context
import android.content.res.Configuration
import androidx.test.core.app.ApplicationProvider
import java.io.IOException
import java.net.SocketTimeoutException
import java.net.UnknownHostException
import java.util.Locale
import java.util.regex.PatternSyntaxException
import java.util.zip.ZipException
import javax.net.ssl.SSLHandshakeException
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [29])
class SubtitleErrorMapperTest {

    private lateinit var baseContext: Context

    @Before
    fun setUp() {
        baseContext = ApplicationProvider.getApplicationContext()
    }

    @Test
    fun neverLeaksTechnicalClassPackageOrStackTraceInArabicOrEnglish() {
        val simulatedFailures = listOf<Pair<SubtitlePipelineStage, Throwable>>(
            SubtitlePipelineStage.DOWNLOAD to NoClassDefFoundError("com.malekplay.translation.SrtSubtitleParser"),
            SubtitlePipelineStage.PARSING to ExceptionInInitializerError(
                PatternSyntaxException("Syntax error in regexp pattern near index 12", """\{\\[^}]*\}""", 12)
            ),
            SubtitlePipelineStage.PLAYER_BINDING to NullPointerException(
                "Attempt to invoke virtual method 'java.lang.String java.lang.Object.toString()' on a null object reference"
            ),
            SubtitlePipelineStage.SEARCH to IllegalStateException("org.json.JSONException: Value <!DOCTYPE at 0 of type java.lang.String"),
            SubtitlePipelineStage.SEARCH to SocketTimeoutException("Read timed out after 30000ms"),
            SubtitlePipelineStage.DOWNLOAD to UnknownHostException("Unable to resolve host \"api.subdl.com\""),
            SubtitlePipelineStage.DOWNLOAD to SSLHandshakeException("javax.net.ssl.SSLProtocolException: handshake failure"),
            SubtitlePipelineStage.ARCHIVE to ZipException("invalid block type"),
            SubtitlePipelineStage.DOWNLOAD to SubtitleHttpException(404, "HTTP 404 Not Found at okhttp3.internal.http"),
            SubtitlePipelineStage.SEARCH to SubtitleHttpException(429, "HTTP 429 Too Many Requests"),
            SubtitlePipelineStage.ENCODING to SubtitlePipelineException(
                stage = SubtitlePipelineStage.ENCODING,
                code = SubtitleErrorCode.ENCODING_TRUNCATED_OR_CORRUPT,
                userMessage = "تعذر فك ترميز ملف الترجمة لأن الملف مقطوع أو تالف"
            ),
            SubtitlePipelineStage.TRANSLATION to RuntimeException("com.google.mlkit.common.MlKitException: Internal error")
        )

        val forbiddenTokens = listOf(
            "com.malekplay",
            "SrtSubtitleParser",
            "androidx.",
            "java.",
            "javax.",
            "kotlin.",
            "okhttp3",
            "Exception",
            "Error",
            "NullPointer",
            "NoClassDefFound",
            "Attempt to invoke"
        )

        for (locale in listOf(Locale("ar"), Locale.ENGLISH)) {
            val localizedContext = contextForLocale(locale)
            for ((stage, throwable) in simulatedFailures) {
                val uiMessage = SubtitleErrorMapper.toUserMessage(
                    context = localizedContext,
                    stage = stage,
                    error = throwable,
                    provider = "subdl"
                )
                assertTrue("UI message must not be blank for $throwable", uiMessage.isNotBlank())
                for (forbidden in forbiddenTokens) {
                    assertFalse(
                        "Leaked forbidden technical token '$forbidden' in UI message '$uiMessage' for $throwable",
                        uiMessage.contains(forbidden, ignoreCase = true)
                    )
                }
            }
        }
    }

    @Test
    fun sanitizeCandidateTextBlocksTechnicalMessagesAndKeepsCleanHumanText() {
        assertNull(SubtitleErrorMapper.sanitizeCandidateText("com.malekplay.translation.SrtSubtitleParser"))
        assertNull(SubtitleErrorMapper.sanitizeCandidateText("Could not initialize class com.malekplay.translation.SrtSubtitleParser"))
        assertNull(SubtitleErrorMapper.sanitizeCandidateText("java.io.EOFException: Unexpected end of ZLIB input stream"))
        assertNull(SubtitleErrorMapper.sanitizeCandidateText("at com.malekplay.network.OnlineSubtitleRepository.download(OnlineSubtitleRepository.kt:912)"))

        val cleanArabic = "الملف لا يحتوي على مقاطع ترجمة صالحة"
        assertTrue(SubtitleErrorMapper.sanitizeCandidateText(cleanArabic) == cleanArabic)
    }

    @Test
    fun classifiesPipelineExceptionsAndHttpStatusesDeterministically() {
        assertTrue(
            SubtitleErrorMapper.classify(SubtitlePipelineStage.DOWNLOAD, NoClassDefFoundError("com.malekplay.translation.SrtSubtitleParser")) ==
                SubtitleErrorCode.INTERNAL_PARSER_FAILURE
        )
        assertTrue(
            SubtitleErrorMapper.classify(SubtitlePipelineStage.DOWNLOAD, SubtitleHttpException(410, "Gone")) ==
                SubtitleErrorCode.DOWNLOAD_LINK_UNAVAILABLE
        )
        assertTrue(
            SubtitleErrorMapper.classify(SubtitlePipelineStage.SEARCH, SubtitleHttpException(429, "Quota")) ==
                SubtitleErrorCode.PROVIDER_QUOTA_OR_BLOCKED
        )
        assertTrue(
            SubtitleErrorMapper.classify(SubtitlePipelineStage.DOWNLOAD, IOException("Canceled")) ==
                SubtitleErrorCode.PROVIDER_CONNECTION_FAILED
        )
    }

    private fun contextForLocale(locale: Locale): Context {
        val config = Configuration(baseContext.resources.configuration)
        config.setLocale(locale)
        return baseContext.createConfigurationContext(config)
    }
}
