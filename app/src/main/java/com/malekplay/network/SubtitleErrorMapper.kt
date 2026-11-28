package com.malekplay.network

import android.content.Context
import android.util.Log
import com.malekplay.R
import java.io.EOFException
import java.io.IOException
import java.nio.charset.CharacterCodingException
import java.util.Locale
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
    ): String {
        fun stringOrFallback(resId: Int, ar: String, en: String): String =
            runCatching { context.getString(resId) }.getOrElse {
                val lang = runCatching {
                    @Suppress("DEPRECATION")
                    val cfg = context.resources.configuration
                    if (android.os.Build.VERSION.SDK_INT >= android.os.Build.VERSION_CODES.N) {
                        cfg.locales[0]?.language
                    } else {
                        cfg.locale?.language
                    }
                }.getOrNull() ?: Locale.getDefault().language
                if (lang.equals("ar", ignoreCase = true)) ar else en
            }

        return when (code) {
            SubtitleErrorCode.NO_MATCHING_RESULTS ->
                stringOrFallback(
                    R.string.subtitle_search_empty,
                    "لا توجد نتائج مطابقة لهذا الاسم أو الحلقة.",
                    "No matching subtitles found for this title or episode."
                )
            SubtitleErrorCode.PROVIDER_CONNECTION_FAILED ->
                if (stage == SubtitlePipelineStage.SEARCH) {
                    stringOrFallback(
                        R.string.subtitle_search_network_error,
                        "تعذر الاتصال بخدمة الترجمة. تحقّق من اتصال الإنترنت ثم أعد المحاولة.",
                        "Could not connect to the subtitle service. Check your internet connection and try again."
                    )
                } else {
                    stringOrFallback(
                        R.string.subtitle_download_network_error,
                        "تعذر تنزيل الترجمة بسبب مشكلة في الاتصال. تحقّق من الإنترنت ثم أعد المحاولة.",
                        "Could not download the subtitle due to a network problem. Check your internet connection and try again."
                    )
                }
            SubtitleErrorCode.PROVIDER_REJECTED,
            SubtitleErrorCode.PROVIDER_QUOTA_OR_BLOCKED ->
                stringOrFallback(
                    R.string.subtitle_search_provider_rejected,
                    "رفض مزود الترجمة الطلب أو تم بلوغ الحد المؤقت للخدمة. انتظر قليلاً أو جرّب لاحقاً.",
                    "The subtitle provider rejected the request or hit a temporary rate limit. Wait a moment or try again later."
                )
            SubtitleErrorCode.PROVIDER_PARSE_FAILED ->
                stringOrFallback(
                    R.string.subtitle_error_provider_invalid_response,
                    "تعذر قراءة نتائج خدمة الترجمة حالياً. جرّب إعادة البحث بعد لحظات.",
                    "Could not read the subtitle service response right now. Please try searching again shortly."
                )
            SubtitleErrorCode.DOWNLOAD_CONNECTION_FAILED ->
                stringOrFallback(
                    R.string.subtitle_download_network_error,
                    "تعذر تنزيل الترجمة بسبب مشكلة في الاتصال. تحقّق من الإنترنت ثم أعد المحاولة.",
                    "Could not download the subtitle due to a network problem. Check your internet connection and try again."
                )
            SubtitleErrorCode.DOWNLOAD_LINK_UNAVAILABLE ->
                stringOrFallback(
                    R.string.subtitle_error_download_link_unavailable,
                    "رابط تنزيل هذه الترجمة غير متاح حالياً. جرّب اختيار نتيجة أخرى.",
                    "The download link for this subtitle is currently unavailable. Try picking another result."
                )
            SubtitleErrorCode.INVALID_RESPONSE_NOT_SUBTITLE ->
                stringOrFallback(
                    R.string.subtitle_error_invalid_response,
                    "أعاد المصدر صفحة غير صالحة بدلاً من ملف الترجمة. جرّب نتيجة أخرى.",
                    "The provider returned an invalid page instead of a subtitle file. Try another result."
                )
            SubtitleErrorCode.ARCHIVE_EMPTY_OR_CORRUPT ->
                stringOrFallback(
                    R.string.subtitle_error_archive_empty_or_corrupt,
                    "تعذر استخراج ملف الترجمة من الأرشيف المضغوط أو لم يُعثر على ملف مناسب للحلقة. جرّب نتيجة أخرى.",
                    "Could not extract a matching subtitle file from the archive. Try another result."
                )
            SubtitleErrorCode.ENCODING_TRUNCATED_OR_CORRUPT ->
                stringOrFallback(
                    R.string.subtitle_error_encoding_corrupt,
                    "ملف الترجمة تالف أو بترميز نصي غير مكتمل. جرّب نتيجة أخرى.",
                    "This subtitle file is corrupted or has incomplete text encoding. Try another result."
                )
            SubtitleErrorCode.UNSUPPORTED_SUBTITLE_FORMAT ->
                stringOrFallback(
                    R.string.subtitle_unsupported_format,
                    "صيغة ملف الترجمة غير مدعومة. جرّب نتيجة أخرى بصيغة SRT أو ASS أو VTT.",
                    "Unsupported subtitle format. Try another result in SRT, ASS, or VTT format."
                )
            SubtitleErrorCode.NO_VALID_SUBTITLE_CUES,
            SubtitleErrorCode.INTERNAL_PARSER_FAILURE ->
                stringOrFallback(
                    R.string.subtitle_error_no_valid_cues,
                    "تم تنزيل الملف لكنه لا يحتوي على مقاطع ترجمة قابلة للتشغيل. جرّب نتيجة أخرى.",
                    "The file downloaded, but it contains no playable subtitle cues. Try another result."
                )
            SubtitleErrorCode.FILE_TOO_LARGE ->
                stringOrFallback(
                    R.string.subtitle_error_file_too_large,
                    "حجم ملف الترجمة يتجاوز الحد المسموح. جرّب نتيجة أخرى.",
                    "The subtitle file exceeds the allowed size limit. Try another result."
                )
            SubtitleErrorCode.PREVIEW_FAILED ->
                stringOrFallback(
                    R.string.subtitle_error_preview_failed,
                    "تعذر تحميل معاينة الترجمة لهذا الملف. جرّب نتيجة أخرى.",
                    "Could not load a preview for this subtitle file. Try another result."
                )
            SubtitleErrorCode.ATTACHMENT_FAILED ->
                stringOrFallback(
                    R.string.subtitle_attach_failed,
                    "تعذر ربط الترجمة بالمشغل الحالي. جرّب نتيجة أخرى.",
                    "Could not attach the subtitle to the active player. Try another result."
                )
            SubtitleErrorCode.PLAYER_NOT_READY ->
                stringOrFallback(
                    R.string.subtitle_player_not_ready,
                    "المشغل غير جاهز لإرفاق الترجمة حالياً.",
                    "The player is not ready to attach subtitles right now."
                )
            SubtitleErrorCode.VIDEO_CHANGED ->
                if (stage == SubtitlePipelineStage.TRANSLATION) {
                    stringOrFallback(
                        R.string.subtitle_video_changed_translate,
                        "تغيّر الفيديو أثناء ترجمة النص بالذكاء الاصطناعي؛ أعد المحاولة على الفيديو الحالي.",
                        "The active video changed while translating subtitles; try again on the current video."
                    )
                } else {
                    stringOrFallback(
                        R.string.subtitle_video_changed_attach,
                        "تغيّر الفيديو أثناء تنزيل الترجمة؛ أعد اختيار الترجمة للفيديو الحالي.",
                        "The active video changed while downloading subtitles; select subtitles again for the current video."
                    )
                }
            SubtitleErrorCode.NO_ACTIVE_VIDEO ->
                stringOrFallback(
                    R.string.subtitle_no_active_video,
                    "لا يوجد فيديو نشط لإرفاق الترجمة به.",
                    "There is no active video to attach subtitles to."
                )
            SubtitleErrorCode.TRANSLATION_FAILED ->
                stringOrFallback(
                    R.string.subtitle_translate_failed,
                    "تعذر إتمام ترجمة النص بالذكاء الاصطناعي حالياً. تحقّق من الاتصال أو جرّب ملف ترجمة آخر.",
                    "Could not complete AI subtitle translation right now. Check your connection or try another subtitle."
                )
        }
    }
}
