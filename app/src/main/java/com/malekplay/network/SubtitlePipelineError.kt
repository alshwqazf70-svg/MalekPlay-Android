package com.malekplay.network

import android.util.Log
import java.io.EOFException
import java.io.IOException
import java.net.SocketTimeoutException
import java.net.UnknownHostException
import java.nio.charset.CharacterCodingException
import java.nio.charset.MalformedInputException
import java.util.regex.PatternSyntaxException
import java.util.zip.ZipException
import javax.net.ssl.SSLException
import org.json.JSONException

enum class SubtitlePipelineStage {
    SEARCH,
    PROVIDER_PARSE,
    DOWNLOAD,
    RESPONSE_VALIDATION,
    ARCHIVE_EXTRACTION,
    ENCODING_DETECTION,
    FORMAT_DETECTION,
    SUBTITLE_PARSING,
    FILE_SAVING,
    PLAYER_ATTACHMENT,
    LOCAL_TRANSLATION
}

enum class SubtitleErrorCode {
    EMPTY_QUERY,
    NO_MATCHING_SUBTITLES,
    NETWORK_UNAVAILABLE,
    PROVIDER_AUTH_OR_QUOTA,
    PROVIDER_HTTP_ERROR,
    PROVIDER_INVALID_RESPONSE,
    DOWNLOAD_FAILED,
    INVALID_SUBTITLE_PAYLOAD,
    HTML_OR_PROTECTION_PAGE,
    UNSUPPORTED_ARCHIVE,
    ARCHIVE_CORRUPT_OR_TRUNCATED,
    ARCHIVE_EMPTY_OR_NO_SUBTITLE,
    FILE_EMPTY,
    FILE_TRUNCATED,
    FILE_TOO_LARGE,
    ENCODING_UNREADABLE,
    UNSUPPORTED_FORMAT,
    NO_VALID_SUBTITLE_CUES,
    FILE_SAVE_FAILED,
    PLAYER_NOT_READY,
    VIDEO_CHANGED,
    PLAYER_ATTACH_FAILED,
    TRANSLATION_FAILED
}

data class SubtitleErrorReport(
    val stage: SubtitlePipelineStage,
    val errorCode: SubtitleErrorCode,
    val userMessageAr: String,
    val technicalSummary: String
)

class SubtitlePipelineException(
    val stage: SubtitlePipelineStage,
    val errorCode: SubtitleErrorCode,
    rawUserMessageAr: String,
    val technicalDetail: String? = null,
    cause: Throwable? = null
) : Exception(SubtitleErrorMapper.ensureSafeArabicMessage(rawUserMessageAr, stage, errorCode), cause) {
    val userMessageAr: String
        get() = message ?: SubtitleErrorMapper.defaultArabicMessage(stage, errorCode)
}

object SubtitleErrorMapper {
    private const val LOG_TAG = "MalekPlaySubtitles"

    private val arabicCharRegex = Regex("""[\u0600-\u06FF]""")
    private val qualifiedClassOrPackageRegex = Regex(
        """\b(?:com|org|net|io|java|javax|kotlin|kotlinx|android|androidx|okhttp3|okio|dalvik|sun)\.[A-Za-z0-9_.$]+\b"""
    )
    private val exceptionOrInternalClassRegex = Regex(
        """\b(?:[A-Z][A-Za-z0-9_]*(?:Exception|Error|Throwable)|SrtSubtitleParser|OnlineSubtitleRepository|Subf2mSubtitleProvider|SubtitleTranslationEngine|SubtitleProviderResultParser|SubtitleResultPolicy|SubtitleQueryCleaner|PlayerViewModel|AssSubtitleParser|AssHandler|ExoPlayer|Media3)\b"""
    )
    private val stackTraceOrUrlRegex = Regex(
        """(?i)(?:^\s*at\s+[A-Za-z0-9_.$]+\(|https?://|file://|caused\s+by:|patternsyntax|noclassdeffound|exceptionininitializer|nullpointer|classcast|malformedinput|charactercoding)"""
    )

    fun containsTechnicalLeak(message: String?): Boolean {
        val trimmed = message?.trim().orEmpty()
        if (trimmed.isEmpty()) return true
        if (!arabicCharRegex.containsMatchIn(trimmed)) return true
        if (qualifiedClassOrPackageRegex.containsMatchIn(trimmed)) return true
        if (exceptionOrInternalClassRegex.containsMatchIn(trimmed)) return true
        if (stackTraceOrUrlRegex.containsMatchIn(trimmed)) return true
        return false
    }

    fun ensureSafeArabicMessage(
        candidate: String?,
        stage: SubtitlePipelineStage,
        errorCode: SubtitleErrorCode
    ): String {
        val trimmed = candidate?.trim().orEmpty()
        return if (!containsTechnicalLeak(trimmed)) {
            trimmed
        } else {
            defaultArabicMessage(stage, errorCode)
        }
    }

    fun defaultCodeForStage(stage: SubtitlePipelineStage): SubtitleErrorCode = when (stage) {
        SubtitlePipelineStage.SEARCH -> SubtitleErrorCode.PROVIDER_HTTP_ERROR
        SubtitlePipelineStage.PROVIDER_PARSE -> SubtitleErrorCode.PROVIDER_INVALID_RESPONSE
        SubtitlePipelineStage.DOWNLOAD -> SubtitleErrorCode.DOWNLOAD_FAILED
        SubtitlePipelineStage.RESPONSE_VALIDATION -> SubtitleErrorCode.INVALID_SUBTITLE_PAYLOAD
        SubtitlePipelineStage.ARCHIVE_EXTRACTION -> SubtitleErrorCode.ARCHIVE_CORRUPT_OR_TRUNCATED
        SubtitlePipelineStage.ENCODING_DETECTION -> SubtitleErrorCode.ENCODING_UNREADABLE
        SubtitlePipelineStage.FORMAT_DETECTION -> SubtitleErrorCode.UNSUPPORTED_FORMAT
        SubtitlePipelineStage.SUBTITLE_PARSING -> SubtitleErrorCode.NO_VALID_SUBTITLE_CUES
        SubtitlePipelineStage.FILE_SAVING -> SubtitleErrorCode.FILE_SAVE_FAILED
        SubtitlePipelineStage.PLAYER_ATTACHMENT -> SubtitleErrorCode.PLAYER_ATTACH_FAILED
        SubtitlePipelineStage.LOCAL_TRANSLATION -> SubtitleErrorCode.TRANSLATION_FAILED
    }

    fun defaultArabicMessage(
        stage: SubtitlePipelineStage,
        errorCode: SubtitleErrorCode
    ): String = when (errorCode) {
        SubtitleErrorCode.EMPTY_QUERY ->
            "أدخل اسم الفيلم أو المسلسل للبحث عن الترجمة."
        SubtitleErrorCode.NO_MATCHING_SUBTITLES ->
            "لم نعثر على ترجمة مطابقة. جرّب تعديل اسم العنوان أو اللغة."
        SubtitleErrorCode.NETWORK_UNAVAILABLE -> when (stage) {
            SubtitlePipelineStage.SEARCH ->
                "تعذر الاتصال بخدمات الترجمة. تحقق من الإنترنت ثم أعد المحاولة."
            else ->
                "تعذر الاتصال بخدمة تنزيل الترجمة. تحقق من الإنترنت ثم أعد المحاولة."
        }
        SubtitleErrorCode.PROVIDER_AUTH_OR_QUOTA ->
            "رفض مزود الترجمة الطلب أو تم تجاوز حد الاستخدام الحالي."
        SubtitleErrorCode.PROVIDER_HTTP_ERROR -> when (stage) {
            SubtitlePipelineStage.SEARCH ->
                "تعذر إتمام البحث لدى خدمة الترجمة حالياً. حاول مرة أخرى بعد قليل."
            else ->
                "تعذر تنزيل ملف الترجمة من المصدر."
        }
        SubtitleErrorCode.PROVIDER_INVALID_RESPONSE ->
            "استجابت خدمة الترجمة ببيانات غير صالحة."
        SubtitleErrorCode.DOWNLOAD_FAILED ->
            "تعذر تنزيل ملف الترجمة."
        SubtitleErrorCode.INVALID_SUBTITLE_PAYLOAD ->
            "الملف الذي تم تنزيله لا يحتوي على ترجمة نصية صالحة."
        SubtitleErrorCode.HTML_OR_PROTECTION_PAGE ->
            "أعاد مصدر الترجمة صفحة ويب بدلاً من ملف الترجمة."
        SubtitleErrorCode.UNSUPPORTED_ARCHIVE ->
            "الملف المضغوط بصيغة RAR أو 7z غير مدعوم حالياً."
        SubtitleErrorCode.ARCHIVE_CORRUPT_OR_TRUNCATED ->
            "الملف المضغوط تالف أو غير مكتمل."
        SubtitleErrorCode.ARCHIVE_EMPTY_OR_NO_SUBTITLE ->
            "الملف المضغوط فارغ أو لا يحتوي على ملف ترجمة صالح."
        SubtitleErrorCode.FILE_EMPTY ->
            "ملف الترجمة فارغ."
        SubtitleErrorCode.FILE_TRUNCATED ->
            "ملف الترجمة غير مكتمل أو مبتور."
        SubtitleErrorCode.FILE_TOO_LARGE ->
            "حجم ملف الترجمة يتجاوز الحد المسموح."
        SubtitleErrorCode.ENCODING_UNREADABLE ->
            "تعذر قراءة ترميز ملف الترجمة."
        SubtitleErrorCode.UNSUPPORTED_FORMAT ->
            "صيغة ملف الترجمة غير مدعومة. استخدم SRT أو VTT أو ASS أو SSA."
        SubtitleErrorCode.NO_VALID_SUBTITLE_CUES ->
            "الملف لا يحتوي على مقاطع ترجمة صالحة."
        SubtitleErrorCode.FILE_SAVE_FAILED ->
            "تعذر حفظ ملف الترجمة على الجهاز."
        SubtitleErrorCode.PLAYER_NOT_READY ->
            "مشغل الفيديو غير جاهز لإرفاق الترجمة."
        SubtitleErrorCode.VIDEO_CHANGED ->
            "تغير الفيديو النشط قبل إرفاق الترجمة."
        SubtitleErrorCode.PLAYER_ATTACH_FAILED ->
            "تم تنزيل الترجمة ولكن تعذر إرفاقها بالمشغل."
        SubtitleErrorCode.TRANSLATION_FAILED ->
            "تعذرت ترجمة ملف الترجمة."
    }

    fun classify(
        throwable: Throwable,
        defaultStage: SubtitlePipelineStage,
        fallbackCode: SubtitleErrorCode = defaultCodeForStage(defaultStage)
    ): SubtitleErrorReport {
        val chain = causalChain(throwable)
        val pipelineError = chain.filterIsInstance<SubtitlePipelineException>().firstOrNull()
        if (pipelineError != null) {
            val safeMessage = ensureSafeArabicMessage(
                pipelineError.userMessageAr,
                pipelineError.stage,
                pipelineError.errorCode
            )
            return SubtitleErrorReport(
                stage = pipelineError.stage,
                errorCode = pipelineError.errorCode,
                userMessageAr = safeMessage,
                technicalSummary = buildTechnicalSummary(throwable, pipelineError.technicalDetail)
            )
        }

        val root = chain.last()
        val combinedRaw = chain.joinToString(" | ") { "${it::class.java.name}: ${it.message.orEmpty()}" }

        val (resolvedStage, resolvedCode) = when {
            chain.any {
                it is NoClassDefFoundError ||
                    it is ExceptionInInitializerError ||
                    it is PatternSyntaxException ||
                    it::class.java.name.contains("SrtSubtitleParser")
            } -> SubtitlePipelineStage.SUBTITLE_PARSING to SubtitleErrorCode.NO_VALID_SUBTITLE_CUES

            chain.any { it is MalformedInputException || it is CharacterCodingException } ->
                SubtitlePipelineStage.ENCODING_DETECTION to SubtitleErrorCode.ENCODING_UNREADABLE

            chain.any { it is ZipException } ->
                SubtitlePipelineStage.ARCHIVE_EXTRACTION to SubtitleErrorCode.ARCHIVE_CORRUPT_OR_TRUNCATED

            chain.any { it is EOFException } -> when (defaultStage) {
                SubtitlePipelineStage.ARCHIVE_EXTRACTION ->
                    SubtitlePipelineStage.ARCHIVE_EXTRACTION to SubtitleErrorCode.ARCHIVE_CORRUPT_OR_TRUNCATED
                else ->
                    SubtitlePipelineStage.RESPONSE_VALIDATION to SubtitleErrorCode.FILE_TRUNCATED
            }

            chain.any {
                it is UnknownHostException ||
                    it is SocketTimeoutException ||
                    it is SSLException ||
                    it is java.net.ConnectException
            } -> defaultStage to SubtitleErrorCode.NETWORK_UNAVAILABLE

            chain.any { it is JSONException } ->
                SubtitlePipelineStage.PROVIDER_PARSE to SubtitleErrorCode.PROVIDER_INVALID_RESPONSE

            combinedRaw.contains("RAR أو 7z") || combinedRaw.contains("RAR") ->
                SubtitlePipelineStage.ARCHIVE_EXTRACTION to SubtitleErrorCode.UNSUPPORTED_ARCHIVE

            combinedRaw.contains("يتجاوز الحد المسموح") ->
                SubtitlePipelineStage.RESPONSE_VALIDATION to SubtitleErrorCode.FILE_TOO_LARGE

            combinedRaw.contains("صفحة ويب") ->
                SubtitlePipelineStage.RESPONSE_VALIDATION to SubtitleErrorCode.HTML_OR_PROTECTION_PAGE

            combinedRaw.contains("الأرشيف لا يحتوي") || combinedRaw.contains("الملف المضغوط فارغ") ->
                SubtitlePipelineStage.ARCHIVE_EXTRACTION to SubtitleErrorCode.ARCHIVE_EMPTY_OR_NO_SUBTITLE

            combinedRaw.contains("فارغ") && defaultStage != SubtitlePipelineStage.SEARCH ->
                SubtitlePipelineStage.RESPONSE_VALIDATION to SubtitleErrorCode.FILE_EMPTY

            root is IOException -> when (defaultStage) {
                SubtitlePipelineStage.SEARCH ->
                    SubtitlePipelineStage.SEARCH to SubtitleErrorCode.NETWORK_UNAVAILABLE
                SubtitlePipelineStage.DOWNLOAD ->
                    SubtitlePipelineStage.DOWNLOAD to SubtitleErrorCode.NETWORK_UNAVAILABLE
                SubtitlePipelineStage.FILE_SAVING ->
                    SubtitlePipelineStage.FILE_SAVING to SubtitleErrorCode.FILE_SAVE_FAILED
                else -> defaultStage to fallbackCode
            }

            else -> defaultStage to fallbackCode
        }

        val candidateMessage = chain
            .mapNotNull { it.message?.trim() }
            .firstOrNull { !containsTechnicalLeak(it) }
        val userMessage = ensureSafeArabicMessage(candidateMessage, resolvedStage, resolvedCode)

        return SubtitleErrorReport(
            stage = resolvedStage,
            errorCode = resolvedCode,
            userMessageAr = userMessage,
            technicalSummary = buildTechnicalSummary(throwable, null)
        )
    }

    fun logAndClassify(
        context: String,
        throwable: Throwable,
        defaultStage: SubtitlePipelineStage,
        fallbackCode: SubtitleErrorCode = defaultCodeForStage(defaultStage)
    ): SubtitleErrorReport {
        val report = classify(throwable, defaultStage, fallbackCode)
        logDiagnostics(context, report, throwable)
        return report
    }

    fun logDiagnostics(
        context: String,
        report: SubtitleErrorReport,
        throwable: Throwable? = null
    ) {
        runCatching {
            val detail = "[context=$context stage=${report.stage} code=${report.errorCode}] ${report.technicalSummary}"
            if (throwable != null) {
                Log.e(LOG_TAG, detail, throwable)
            } else {
                Log.w(LOG_TAG, detail)
            }
        }
    }

    fun logProviderWarning(provider: String, stage: SubtitlePipelineStage, detail: String, throwable: Throwable? = null) {
        runCatching {
            val message = "[provider=$provider stage=$stage] $detail"
            if (throwable != null) {
                Log.w(LOG_TAG, message, throwable)
            } else {
                Log.w(LOG_TAG, message)
            }
        }
    }

    private fun causalChain(throwable: Throwable): List<Throwable> {
        val seen = LinkedHashSet<Throwable>()
        var current: Throwable? = throwable
        while (current != null && seen.add(current) && seen.size < 12) {
            current = current.cause
        }
        return seen.toList()
    }

    private fun buildTechnicalSummary(throwable: Throwable, extraDetail: String?): String {
        val chainText = causalChain(throwable).joinToString(" -> ") { err ->
            val msg = err.message?.replace('\n', ' ')?.take(240).orEmpty()
            if (msg.isBlank()) err::class.java.name else "${err::class.java.name}: $msg"
        }
        return if (!extraDetail.isNullOrBlank()) "$extraDetail | $chainText" else chainText
    }
}
