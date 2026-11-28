package com.malekplay.network

import android.content.Context
import android.util.Log
import com.malekplay.R
import java.io.EOFException
import java.io.IOException
import java.nio.charset.CharacterCodingException
import java.util.regex.PatternSyntaxException
import java.util.zip.ZipException
import org.json.JSONException

/** Pipeline stages for online subtitle search, download, validation, parsing, and player attachment. */
enum class SubtitlePipelineStage {
    SEARCH,
    PREVIEW,
    DOWNLOAD,
    VALIDATION,
    ARCHIVE,
    ENCODING,
    PARSING,
    ATTACHMENT,
    PLAYER_BINDING,
    TRANSLATION
}

/** Stable, testable error codes describing why a subtitle operation failed. */
enum class SubtitleErrorCode {
    NO_MATCHING_RESULTS,
    PROVIDER_CONNECTION_FAILED,
    PROVIDER_REJECTED,
    PROVIDER_QUOTA_OR_BLOCKED,
    PROVIDER_PARSE_FAILED,
    DOWNLOAD_CONNECTION_FAILED,
    DOWNLOAD_LINK_UNAVAILABLE,
    INVALID_RESPONSE_NOT_SUBTITLE,
    ARCHIVE_EMPTY_OR_CORRUPT,
    ENCODING_TRUNCATED_OR_CORRUPT,
    UNSUPPORTED_SUBTITLE_FORMAT,
    NO_VALID_SUBTITLE_CUES,
    INTERNAL_PARSER_FAILURE,
    FILE_TOO_LARGE,
    PREVIEW_FAILED,
    ATTACHMENT_FAILED,
    PLAYER_NOT_READY,
    VIDEO_CHANGED,
    NO_ACTIVE_VIDEO,
    TRANSLATION_FAILED
}

/**
 * Structured subtitle pipeline exception carrying a machine-testable [stage] and [code]
 * while preserving full developer diagnostics for Logcat.
 */
class SubtitlePipelineException(
    val stage: SubtitlePipelineStage,
    val code: SubtitleErrorCode,
    userMessage: String,
    val provider: String? = null,
    val technicalDetail: String? = null,
    cause: Throwable? = null
) : IllegalStateException(userMessage, cause)

object SubtitleErrorMapper {
    private const val LOG_TAG = "MalekPlaySubtitles"

    private val TECHNICAL_LEAK_PATTERN = Regex(
        """(?i)(?:\b(?:com|org|net|io|java|javax|kotlin|kotlinx|android|androidx|okhttp3?|dalvik)\.[A-Za-z0-9_.$]+""" +
            """|\b[A-Za-z0-9_$]*(?:Exception|Error|Throwable)\b""" +
            """|\bSrtSubtitleParser\b|\bOnlineSubtitleRepository\b|\bSubf2mSubtitleProvider\b|\bPlayerViewModel\b""" +
            """|\bCould not initialize class\b|\bAttempt to invoke virtual method\b|\bnull object reference\b""" +
            """|(?:^|\n)\s*at\s+[A-Za-z0-9_.$]+\([A-Za-z0-9_.:]+\))"""
    )

    /** Logs developer-facing failure context to Logcat without crashing local JVM unit tests. */
    fun logFailure(
        stage: SubtitlePipelineStage,
        error: Throwable,
        provider: String? = null,
        detail: String? = null
    ) {
        val resolvedCode = classify(stage, error)
        val effectiveProvider = provider ?: (error as? SubtitlePipelineException)?.provider
        val providerPart = effectiveProvider?.let { " provider=$it" }.orEmpty()
        val detailPart = detail?.takeIf { it.isNotBlank() }?.let { " detail=$it" }
            ?: (error as? SubtitlePipelineException)?.technicalDetail?.let { " detail=$it" }
            ?: ""
        val summary = "Subtitle pipeline failure [stage=$stage code=$resolvedCode$providerPart$detailPart]: " +
            "${error.javaClass.name}: ${error.message.orEmpty().take(300)}"
        runCatching { Log.e(LOG_TAG, summary, error) }
    }

    /** Classifies any [Throwable] into a deterministic [SubtitleErrorCode] for testing and UI mapping. */
    fun classify(
        stage: SubtitlePipelineStage,
        error: Throwable
    ): SubtitleErrorCode = classifyWithStage(error, stage).second

    /** Classifies any [Throwable] into a deterministic `(stage, code)` pair. */
    fun classifyWithStage(
        error: Throwable,
        defaultStage: SubtitlePipelineStage
    ): Pair<SubtitlePipelineStage, SubtitleErrorCode> {
        if (error is SubtitlePipelineException) {
            return error.stage to error.code
        }
        if (error is SubtitleHttpException) {
            return when {
                error.statusCode == 429 ->
                    defaultStage to SubtitleErrorCode.PROVIDER_QUOTA_OR_BLOCKED
                defaultStage == SubtitlePipelineStage.SEARCH -> {
                    val code = if (error.statusCode in listOf(401, 403)) {
                        SubtitleErrorCode.PROVIDER_REJECTED
                    } else {
                        SubtitleErrorCode.PROVIDER_CONNECTION_FAILED
                    }
                    SubtitlePipelineStage.SEARCH to code
                }
                error.statusCode in listOf(404, 410, 403, 401) ->
                    SubtitlePipelineStage.DOWNLOAD to SubtitleErrorCode.DOWNLOAD_LINK_UNAVAILABLE
                else ->
                    SubtitlePipelineStage.DOWNLOAD to SubtitleErrorCode.DOWNLOAD_CONNECTION_FAILED
            }
        }
        if (error is ZipException) {
            return SubtitlePipelineStage.ARCHIVE to SubtitleErrorCode.ARCHIVE_EMPTY_OR_CORRUPT
        }
        if (error is CharacterCodingException) {
            return SubtitlePipelineStage.ENCODING to SubtitleErrorCode.ENCODING_TRUNCATED_OR_CORRUPT
        }
        if (error is EOFException) {
            return if (defaultStage == SubtitlePipelineStage.SEARCH) {
                SubtitlePipelineStage.SEARCH to SubtitleErrorCode.PROVIDER_CONNECTION_FAILED
            } else {
                SubtitlePipelineStage.ENCODING to SubtitleErrorCode.ENCODING_TRUNCATED_OR_CORRUPT
            }
        }
        if (error is JSONException) {
            return if (defaultStage == SubtitlePipelineStage.SEARCH) {
                SubtitlePipelineStage.SEARCH to SubtitleErrorCode.PROVIDER_PARSE_FAILED
            } else {
                SubtitlePipelineStage.VALIDATION to SubtitleErrorCode.INVALID_RESPONSE_NOT_SUBTITLE
            }
        }
        if (error is IOException) {
            return when (defaultStage) {
                SubtitlePipelineStage.SEARCH ->
                    SubtitlePipelineStage.SEARCH to SubtitleErrorCode.PROVIDER_CONNECTION_FAILED
                SubtitlePipelineStage.PREVIEW ->
                    SubtitlePipelineStage.PREVIEW to SubtitleErrorCode.PROVIDER_CONNECTION_FAILED
                else ->
                    SubtitlePipelineStage.DOWNLOAD to SubtitleErrorCode.PROVIDER_CONNECTION_FAILED
            }
        }
        if (error is PatternSyntaxException || error is LinkageError || error is Error) {
            return when (defaultStage) {
                SubtitlePipelineStage.SEARCH ->
                    SubtitlePipelineStage.SEARCH to SubtitleErrorCode.PROVIDER_PARSE_FAILED
                SubtitlePipelineStage.TRANSLATION ->
                    SubtitlePipelineStage.TRANSLATION to SubtitleErrorCode.TRANSLATION_FAILED
                SubtitlePipelineStage.ATTACHMENT, SubtitlePipelineStage.PLAYER_BINDING ->
                    SubtitlePipelineStage.ATTACHMENT to SubtitleErrorCode.ATTACHMENT_FAILED
                SubtitlePipelineStage.PREVIEW ->
                    SubtitlePipelineStage.PREVIEW to SubtitleErrorCode.PREVIEW_FAILED
                else ->
                    SubtitlePipelineStage.PARSING to SubtitleErrorCode.INTERNAL_PARSER_FAILURE
            }
        }

        val raw = error.message.orEmpty()
        return when {
            raw.contains("يتجاوز الحد المسموح") || raw.contains("كبير جد") || raw.contains("exceeds", ignoreCase = true) ->
                SubtitlePipelineStage.VALIDATION to SubtitleErrorCode.FILE_TOO_LARGE
            raw.contains("الأرشيف") || raw.contains("المضغوط") || raw.contains("ZIP", ignoreCase = true) ->
                SubtitlePipelineStage.ARCHIVE to SubtitleErrorCode.ARCHIVE_EMPTY_OR_CORRUPT
            raw.contains("ترميز") || raw.contains("مبتور") || raw.contains("مقطوع") ->
                SubtitlePipelineStage.ENCODING to SubtitleErrorCode.ENCODING_TRUNCATED_OR_CORRUPT
            raw.contains("صيغة الترجمة غير مدعومة") || raw.contains("Unsupported subtitle format", ignoreCase = true) ->
                SubtitlePipelineStage.PARSING to SubtitleErrorCode.UNSUPPORTED_SUBTITLE_FORMAT
            raw.contains("مقاطع ترجمة") || raw.contains("أسطر توقيت") || raw.contains("ملف الترجمة فارغ") ->
                SubtitlePipelineStage.PARSING to SubtitleErrorCode.NO_VALID_SUBTITLE_CUES
            raw.contains("ليس ملف ترجمة") || raw.contains("نوع استجابة التنزيل") || raw.contains("تنزيل فارغ") ->
                SubtitlePipelineStage.VALIDATION to SubtitleErrorCode.INVALID_RESPONSE_NOT_SUBTITLE
            raw.contains("رابط التنزيل") ->
                SubtitlePipelineStage.DOWNLOAD to SubtitleErrorCode.DOWNLOAD_LINK_UNAVAILABLE
            defaultStage == SubtitlePipelineStage.SEARCH ->
                SubtitlePipelineStage.SEARCH to SubtitleErrorCode.PROVIDER_PARSE_FAILED
            defaultStage == SubtitlePipelineStage.PREVIEW ->
                SubtitlePipelineStage.PREVIEW to SubtitleErrorCode.PREVIEW_FAILED
            defaultStage == SubtitlePipelineStage.ATTACHMENT || defaultStage == SubtitlePipelineStage.PLAYER_BINDING ->
                SubtitlePipelineStage.ATTACHMENT to SubtitleErrorCode.ATTACHMENT_FAILED
            defaultStage == SubtitlePipelineStage.TRANSLATION ->
                SubtitlePipelineStage.TRANSLATION to SubtitleErrorCode.TRANSLATION_FAILED
            else ->
                SubtitlePipelineStage.DOWNLOAD to SubtitleErrorCode.INVALID_RESPONSE_NOT_SUBTITLE
        }
    }

    /** Returns true if [text] contains any package path, exception/class identifier, or stack frame. */
    fun containsTechnicalLeak(text: String?): Boolean {
        if (text.isNullOrBlank()) return false
        return TECHNICAL_LEAK_PATTERN.containsMatchIn(text)
    }

    /**
     * Returns [raw] trimmed ONLY when it is non-blank and free of technical class names, package
     * identifiers, exception types, and stack trace frames; otherwise returns `null`.
     */
    fun sanitizeCandidateText(raw: String?): String? {
        val trimmed = raw?.trim()?.takeIf { it.isNotEmpty() && it.length <= 240 } ?: return null
        if (containsTechnicalLeak(trimmed)) return null
        return trimmed
    }

    /**
     * Converts any [Throwable] into a clean, localized user-facing message.
     * Guarantees that class names, package paths, and stack traces never leak to the UI.
     */
    fun toUserMessage(
        context: Context,
        stage: SubtitlePipelineStage,
        error: Throwable,
        provider: String? = null
    ): String {
        val (resolvedStage, code) = classifyWithStage(error, stage)
        logFailure(resolvedStage, error, provider ?: (error as? SubtitlePipelineException)?.provider)

        if (error is IllegalArgumentException && stage == SubtitlePipelineStage.SEARCH) {
            sanitizeCandidateText(error.message)?.let { return it }
        }
        if (error is SubtitleHttpException) {
            sanitizeCandidateText(error.message)?.let { return it }
        }

        return messageForCode(context, code, resolvedStage)
    }

    fun toUserMessage(
        context: Context,
        error: Throwable,
        defaultStage: SubtitlePipelineStage
    ): String = toUserMessage(context = context, stage = defaultStage, error = error)

    fun messageForCode(
        context: Context,
        code: SubtitleErrorCode,
        stage: SubtitlePipelineStage = SubtitlePipelineStage.DOWNLOAD
    ): String = when (code) {
        SubtitleErrorCode.NO_MATCHING_RESULTS ->
            context.getString(R.string.subtitle_search_empty)
        SubtitleErrorCode.PROVIDER_CONNECTION_FAILED ->
            if (stage == SubtitlePipelineStage.SEARCH) {
                context.getString(R.string.subtitle_search_network_error)
            } else {
                context.getString(R.string.subtitle_download_network_error)
            }
        SubtitleErrorCode.PROVIDER_REJECTED,
        SubtitleErrorCode.PROVIDER_QUOTA_OR_BLOCKED ->
            context.getString(R.string.subtitle_search_provider_rejected)
        SubtitleErrorCode.PROVIDER_PARSE_FAILED ->
            context.getString(R.string.subtitle_error_provider_invalid_response)
        SubtitleErrorCode.DOWNLOAD_CONNECTION_FAILED ->
            context.getString(R.string.subtitle_download_network_error)
        SubtitleErrorCode.DOWNLOAD_LINK_UNAVAILABLE ->
            context.getString(R.string.subtitle_error_download_link_unavailable)
        SubtitleErrorCode.INVALID_RESPONSE_NOT_SUBTITLE ->
            context.getString(R.string.subtitle_error_invalid_response)
        SubtitleErrorCode.ARCHIVE_EMPTY_OR_CORRUPT ->
            context.getString(R.string.subtitle_error_archive_empty_or_corrupt)
        SubtitleErrorCode.ENCODING_TRUNCATED_OR_CORRUPT ->
            context.getString(R.string.subtitle_error_encoding_corrupt)
        SubtitleErrorCode.UNSUPPORTED_SUBTITLE_FORMAT ->
            context.getString(R.string.subtitle_unsupported_format)
        SubtitleErrorCode.NO_VALID_SUBTITLE_CUES,
        SubtitleErrorCode.INTERNAL_PARSER_FAILURE ->
            context.getString(R.string.subtitle_error_no_valid_cues)
        SubtitleErrorCode.FILE_TOO_LARGE ->
            context.getString(R.string.subtitle_error_file_too_large)
        SubtitleErrorCode.PREVIEW_FAILED ->
            context.getString(R.string.subtitle_error_preview_failed)
        SubtitleErrorCode.ATTACHMENT_FAILED ->
            context.getString(R.string.subtitle_attach_failed)
        SubtitleErrorCode.PLAYER_NOT_READY ->
            context.getString(R.string.subtitle_player_not_ready)
        SubtitleErrorCode.VIDEO_CHANGED ->
            if (stage == SubtitlePipelineStage.TRANSLATION) {
                context.getString(R.string.subtitle_video_changed_translate)
            } else {
                context.getString(R.string.subtitle_video_changed_attach)
            }
        SubtitleErrorCode.NO_ACTIVE_VIDEO ->
            context.getString(R.string.subtitle_no_active_video)
        SubtitleErrorCode.TRANSLATION_FAILED ->
            context.getString(R.string.subtitle_translate_failed)
    }
}
