package com.malekplay.network

import android.content.Context
import android.net.Uri
import android.os.Build
import android.provider.OpenableColumns
import com.malekplay.translation.SrtSubtitleParser
import okhttp3.Call
import okhttp3.Callback
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import org.json.JSONObject
import org.json.JSONArray
import java.io.File
import java.io.FileOutputStream
import java.io.ByteArrayOutputStream
import java.io.InputStream
import java.io.IOException
import java.nio.charset.Charset
import java.util.Locale
import java.util.concurrent.TimeUnit
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.ExecutionException
import java.util.concurrent.FutureTask
import java.util.zip.GZIPInputStream
import java.util.zip.ZipInputStream
import kotlin.coroutines.resume
import kotlin.coroutines.resumeWithException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withContext

internal class SubtitleHttpException(val statusCode: Int, message: String) : IOException(message)

/** Validates every subtitle download hop before the client opens its next connection. */
internal fun isSafeSubtitleDownloadUrl(rawUrl: String, allowedDomain: String? = null): Boolean =
    runCatching {
        val uri = java.net.URI(rawUrl)
        val host = uri.host?.lowercase(Locale.ROOT) ?: return@runCatching false
        if (!uri.scheme.equals("https", ignoreCase = true) ||
            uri.rawUserInfo != null || uri.port !in listOf(-1, 443)
        ) {
            return@runCatching false
        }
        val domain = allowedDomain?.lowercase(Locale.ROOT) ?: return@runCatching true
        host == domain || host.endsWith(".$domain")
    }.getOrDefault(false)

data class OnlineSubtitle(
    val fileId: Long,
    val language: String,
    val release: String,
    val downloads: Int,
    val format: String,
    val sourceId: String = fileId.toString(),
    val provider: String = "opensubtitles",
    val downloadUrl: String? = null,
    val matchScore: Int? = null,
    /** Season/episode requested by the user; describes the search scope, not provider verification. */
    val seasonNumber: Int? = null,
    val episodeNumber: Int? = null,
    /** Provider-confirmed episode metadata, separate from the requested search scope. */
    val providerSeasonNumber: Int? = null,
    val providerEpisodeNumber: Int? = null,
    val providerEpisodeEnd: Int? = null,
    val fullSeasonPack: Boolean = false,
    val matchConfidence: SubtitleMatchConfidence = SubtitleMatchConfidence.POSSIBLE,
    val matchedTitle: String? = null,
    val candidateYear: Int? = null
)

/** Collision-resistant, filesystem-safe cache token for untrusted provider identifiers. */
internal fun subtitleCacheToken(sourceId: String): String {
    val digest = java.security.MessageDigest.getInstance("SHA-256")
        .digest(sourceId.toByteArray(Charsets.UTF_8))
    val hex = "0123456789abcdef"
    return buildString(digest.size * 2) {
        digest.forEach { byte ->
            val value = byte.toInt() and 0xff
            append(hex[value ushr 4])
            append(hex[value and 0x0f])
        }
    }
}

private val MICRODVD_LINE_REGEX = Regex("""^\s*\{(\d+)\}\{(\d+)\}(.*)$""")
private val SUBVIEWER_TIMING_REGEX = Regex("""^\s*(\d{1,2}:\d{2}:\d{2}[.,]\d{2,3}),(\d{1,2}:\d{2}:\d{2}[.,]\d{2,3})\s*$""")
private val SBV_TIMING_REGEX = Regex("""^\s*(\d{1,2}:\d{2}:\d{2}\.\d{3}),(\d{1,2}:\d{2}:\d{2}\.\d{3})\s*$""")

private val UTF8_BOM = byteArrayOf(0xEF.toByte(), 0xBB.toByte(), 0xBF.toByte())

private fun cleanTimestampLine(line: String): String =
    SrtSubtitleParser.cleanTimingLine(line)

private fun hasSubtitleTimestampLine(text: String): Boolean =
    SrtSubtitleParser.hasTimingLine(text)

private fun isAssDialogueText(text: String): Boolean {
    if (!text.contains("[Events]", ignoreCase = true)) return false
    var inEvents = false
    var startCol = 1
    var endCol = 2
    var minCols = 4
    for (rawLine in text.lineSequence()) {
        val trimmed = rawLine.trim()
        if (trimmed.startsWith("[") && trimmed.endsWith("]")) {
            inEvents = trimmed.equals("[Events]", ignoreCase = true)
            continue
        }
        if (!inEvents) continue
        if (trimmed.startsWith("Format:", ignoreCase = true)) {
            val cols = trimmed.substringAfter(':').split(',').map { it.trim().lowercase(Locale.ROOT) }
            val sIdx = cols.indexOf("start")
            val eIdx = cols.indexOf("end")
            if (sIdx >= 0 && eIdx >= 0) {
                startCol = sIdx
                endCol = eIdx
                minCols = maxOf(sIdx, eIdx) + 1
            }
            continue
        }
        if (!trimmed.startsWith("Dialogue:", ignoreCase = true)) continue
        val parts = trimmed.substringAfter(':').split(',', limit = minCols + 1)
        if (parts.size >= minCols) {
            val s = SrtSubtitleParser.assTimeToSrt(parts[startCol].trim())
            val e = SrtSubtitleParser.assTimeToSrt(parts[endCol].trim())
            val sMs = s?.let(SrtSubtitleParser::parseFlexibleTimestampMillis)
            val eMs = e?.let(SrtSubtitleParser::parseFlexibleTimestampMillis)
            if (sMs != null && eMs != null && eMs >= sMs) return true
        }
    }
    return false
}

private fun formatSrtTimestampFromMillis(totalMillis: Long): String {
    val safe = totalMillis.coerceAtLeast(0L)
    val hours = safe / 3_600_000L
    val minutes = (safe / 60_000L) % 60L
    val seconds = (safe / 1_000L) % 60L
    val millis = safe % 1_000L
    return "%02d:%02d:%02d,%03d".format(Locale.ROOT, hours, minutes, seconds, millis)
}

/** Converts MicroDVD ({start}{end}text) or SubViewer (HH:MM:SS.cc,HH:MM:SS.cc) to SRT when matched. */
internal fun convertLegacySubToSrtIfApplicable(text: String): String? {
    val lines = text.replace("\r\n", "\n").replace('\r', '\n').lines()
    val microLines = lines.mapNotNull { line -> MICRODVD_LINE_REGEX.matchEntire(line)?.let { it to line } }
    if (microLines.size >= 2) {
        var fps = 23.976
        val firstMatch = microLines.first().first
        if (firstMatch.groupValues[1] == "1" && firstMatch.groupValues[2] == "1") {
            firstMatch.groupValues[3].trim().toDoubleOrNull()?.takeIf { it in 10.0..120.0 }?.let { fps = it }
        }
        val srtCues = ArrayList<String>(microLines.size)
        for ((match, _) in microLines) {
            val startFrame = match.groupValues[1].toLongOrNull() ?: continue
            val endFrame = match.groupValues[2].toLongOrNull() ?: continue
            if (startFrame == 1L && endFrame == 1L && match.groupValues[3].trim().toDoubleOrNull() != null) continue
            val startMs = ((startFrame * 1000.0) / fps).toLong()
            val endMs = ((endFrame * 1000.0) / fps).toLong().coerceAtLeast(startMs + 500L)
            val body = match.groupValues[3]
                .replace(Regex("""\{[^}]*\}"""), "")
                .replace("|", "\n")
                .trim()
            if (body.isBlank()) continue
            srtCues += "${srtCues.size + 1}\n${formatSrtTimestampFromMillis(startMs)} --> ${formatSrtTimestampFromMillis(endMs)}\n$body"
        }
        if (srtCues.isNotEmpty()) return srtCues.joinToString("\n\n") + "\n"
    }

    val subViewerIndices = lines.indices.filter {
        SUBVIEWER_TIMING_REGEX.matches(lines[it]) || SBV_TIMING_REGEX.matches(lines[it])
    }
    if (subViewerIndices.size >= 2) {
        val srtCues = ArrayList<String>(subViewerIndices.size)
        for (pos in subViewerIndices.indices) {
            val lineIdx = subViewerIndices[pos]
            val match = SUBVIEWER_TIMING_REGEX.matchEntire(lines[lineIdx])
                ?: SBV_TIMING_REGEX.matchEntire(lines[lineIdx])
                ?: continue
            fun normalizeSubViewerTime(raw: String): String {
                val fixed = raw.replace('.', ',')
                val hms = fixed.substringBefore(',').split(':')
                val hours = hms.getOrElse(0) { "00" }.padStart(2, '0')
                val minutes = hms.getOrElse(1) { "00" }.padStart(2, '0')
                val seconds = hms.getOrElse(2) { "00" }.padStart(2, '0')
                val frac = fixed.substringAfter(',', "")
                val millis = when (frac.length) {
                    2 -> "${frac}0"
                    1 -> "${frac}00"
                    else -> frac.take(3).padStart(3, '0')
                }
                return "$hours:$minutes:$seconds,$millis"
            }
            val start = normalizeSubViewerTime(match.groupValues[1])
            val end = normalizeSubViewerTime(match.groupValues[2])
            val nextTimingIdx = subViewerIndices.getOrNull(pos + 1) ?: lines.size
            val body = lines.subList(lineIdx + 1, nextTimingIdx)
                .takeWhile { it.isNotBlank() && !it.trimStart().startsWith("[") }
                .joinToString("\n")
                .replace("[br]", "\n", ignoreCase = true)
                .trim()
            if (body.isBlank()) continue
            srtCues += "${srtCues.size + 1}\n$start --> $end\n$body"
        }
        if (srtCues.isNotEmpty()) return srtCues.joinToString("\n\n") + "\n"
    }
    return null
}

private fun unsupportedArchiveTypeMessage(bytes: ByteArray): String? {
    if (bytes.size >= 4 &&
        bytes[0] == 0x52.toByte() && bytes[1] == 0x61.toByte() &&
        bytes[2] == 0x72.toByte() && bytes[3] == 0x21.toByte()
    ) {
        return "ملف الترجمة مضغوط بصيغة RAR غير المدعومة؛ جرّب نتيجة أخرى بصيغة SRT أو ZIP."
    }
    if (bytes.size >= 6 &&
        bytes[0] == 0x37.toByte() && bytes[1] == 0x7A.toByte() &&
        bytes[2] == 0xBC.toByte() && bytes[3] == 0xAF.toByte() &&
        bytes[4] == 0x27.toByte() && bytes[5] == 0x1C.toByte()
    ) {
        return "ملف الترجمة مضغوط بصيغة 7z غير المدعومة؛ جرّب نتيجة أخرى بصيغة SRT أو ZIP."
    }
    return null
}

/**
 * Decodes subtitle bytes with explicit BOM handling (UTF-8, UTF-16LE/BE, UTF-32LE/BE),
 * strict truncated/corrupt UTF-8 rejection (never turning truncated UTF-8 into Windows-1256 mojibake),
 * control-character sanitization, and Windows-1256 vs Windows-1252 disambiguation.
 */
internal fun decodeSubtitleBytes(bytes: ByteArray, preferArabicLegacy: Boolean = false): String {
    if (bytes.isEmpty()) {
        throw SubtitlePipelineException(
            stage = SubtitlePipelineStage.VALIDATION,
            code = SubtitleErrorCode.INVALID_RESPONSE_NOT_SUBTITLE,
            userMessage = "ملف الترجمة فارغ"
        )
    }
    // Handle UTF-32 BOMs before UTF-16LE (FF FE 00 00 shares FF FE prefix with UTF-16LE).
    if (bytes.size >= 4 &&
        bytes[0] == 0xFF.toByte() && bytes[1] == 0xFE.toByte() &&
        bytes[2] == 0x00.toByte() && bytes[3] == 0x00.toByte()
    ) {
        if ((bytes.size - 4) % 4 != 0) {
            throw SubtitlePipelineException(
                stage = SubtitlePipelineStage.ENCODING,
                code = SubtitleErrorCode.ENCODING_TRUNCATED_OR_CORRUPT,
                userMessage = "ملف الترجمة مبتور أو يحتوي على ترميز نصي تالف"
            )
        }
        return SrtSubtitleParser.sanitizeDecodedText(
            String(bytes, 4, bytes.size - 4, java.nio.charset.Charset.forName("UTF-32LE"))
        )
    }
    if (bytes.size >= 4 &&
        bytes[0] == 0x00.toByte() && bytes[1] == 0x00.toByte() &&
        bytes[2] == 0xFE.toByte() && bytes[3] == 0xFF.toByte()
    ) {
        if ((bytes.size - 4) % 4 != 0) {
            throw SubtitlePipelineException(
                stage = SubtitlePipelineStage.ENCODING,
                code = SubtitleErrorCode.ENCODING_TRUNCATED_OR_CORRUPT,
                userMessage = "ملف الترجمة مبتور أو يحتوي على ترميز نصي تالف"
            )
        }
        return SrtSubtitleParser.sanitizeDecodedText(
            String(bytes, 4, bytes.size - 4, java.nio.charset.Charset.forName("UTF-32BE"))
        )
    }
    val hasUtf16Bom =
        (bytes.size >= 2 && bytes[0] == 0xFF.toByte() && bytes[1] == 0xFE.toByte()) ||
            (bytes.size >= 2 && bytes[0] == 0xFE.toByte() && bytes[1] == 0xFF.toByte())
    if (hasUtf16Bom) {
        return try {
            SrtSubtitleParser.decode(bytes)
        } catch (err: Exception) {
            throw SubtitlePipelineException(
                stage = SubtitlePipelineStage.ENCODING,
                code = SubtitleErrorCode.ENCODING_TRUNCATED_OR_CORRUPT,
                userMessage = "ملف الترجمة مبتور أو يحتوي على ترميز نصي تالف",
                cause = err
            )
        }
    }
    val hasUtf8Bom =
        bytes.size >= 3 && bytes[0] == 0xEF.toByte() && bytes[1] == 0xBB.toByte() && bytes[2] == 0xBF.toByte()
    if (hasUtf8Bom) {
        return try {
            SrtSubtitleParser.decode(bytes)
        } catch (err: Exception) {
            throw SubtitlePipelineException(
                stage = SubtitlePipelineStage.ENCODING,
                code = SubtitleErrorCode.ENCODING_TRUNCATED_OR_CORRUPT,
                userMessage = "ملف الترجمة مبتور أو يحتوي على ترميز نصي تالف",
                cause = err
            )
        }
    }

    // Check BOM-less UTF-16 first.
    val evenZeros = bytes.indices.count { it % 2 == 0 && bytes[it] == 0.toByte() }
    val oddZeros = bytes.indices.count { it % 2 == 1 && bytes[it] == 0.toByte() }
    val evenCount = (bytes.size + 1) / 2
    val oddCount = bytes.size / 2
    val looksUtf16 = (oddCount > 0 && evenZeros >= 2 && evenZeros * 3 >= evenCount) ||
        (evenCount > 0 && oddZeros >= 2 && oddZeros * 3 >= oddCount)
    if (looksUtf16) {
        return try {
            SrtSubtitleParser.decode(bytes)
        } catch (err: Exception) {
            throw SubtitlePipelineException(
                stage = SubtitlePipelineStage.ENCODING,
                code = SubtitleErrorCode.ENCODING_TRUNCATED_OR_CORRUPT,
                userMessage = "ملف الترجمة مبتور أو يحتوي على ترميز نصي تالف",
                cause = err
            )
        }
    }

    // Strict UTF-8 check: never fall back to Windows-1256 on truncated or corrupted UTF-8!
    val utf8Check = SrtSubtitleParser.inspectUtf8(bytes, 0)
    when (utf8Check.status) {
        SrtSubtitleParser.Utf8Status.VALID -> {
            val clean = utf8Check.text.orEmpty()
            ensureNotQuestionMarkMojibake(clean)
            return clean
        }
        SrtSubtitleParser.Utf8Status.TRUNCATED,
        SrtSubtitleParser.Utf8Status.CORRUPT_UTF8 -> {
            throw SubtitlePipelineException(
                stage = SubtitlePipelineStage.ENCODING,
                code = SubtitleErrorCode.ENCODING_TRUNCATED_OR_CORRUPT,
                userMessage = "ملف الترجمة مبتور أو يحتوي على ترميز نصي تالف"
            )
        }
        SrtSubtitleParser.Utf8Status.NOT_UTF8 -> Unit
    }

    // Legacy 8-bit encodings: distinguish Windows-1256 (Arabic) vs Windows-1252 (Western/Latin).
    val win1256Strict = runCatching {
        java.nio.charset.Charset.forName("windows-1256").newDecoder()
            .onMalformedInput(java.nio.charset.CodingErrorAction.REPORT)
            .onUnmappableCharacter(java.nio.charset.CodingErrorAction.REPORT)
            .decode(java.nio.ByteBuffer.wrap(bytes))
            .toString()
    }.getOrNull()
    val win1256Lenient = runCatching {
        String(bytes, java.nio.charset.Charset.forName("windows-1256"))
    }.getOrNull()
    val win1252 = runCatching {
        String(bytes, java.nio.charset.Charset.forName("windows-1252"))
    }.getOrNull()
    val arabicLetters = (win1256Strict ?: win1256Lenient)?.count {
        it in '\u0621'..'\u064A' || it in '\u0671'..'\u06D3'
    } ?: 0
    val chosenText = if (preferArabicLegacy || arabicLetters >= 2) {
        win1256Strict ?: win1256Lenient ?: win1252 ?: SrtSubtitleParser.decode(bytes)
    } else {
        win1252 ?: win1256Lenient ?: SrtSubtitleParser.decode(bytes)
    }
    val sanitized = SrtSubtitleParser.sanitizeDecodedText(chosenText).replace("\uFFFD", "")
    ensureNotQuestionMarkMojibake(sanitized)
    return sanitized
}

private fun ensureNotQuestionMarkMojibake(text: String) {
    // Reject files whose dialogue lines were destroyed into "???? ????" replacement runs
    // with zero real Arabic or Latin letters.
    val dialogueSample = text.lineSequence()
        .map { it.trim() }
        .filter { line ->
            line.isNotEmpty() &&
                !line.equals("WEBVTT", ignoreCase = true) &&
                !SrtSubtitleParser.isCueIndexLine(line) &&
                !SrtSubtitleParser.isTimingLine(line)
        }
        .take(30)
        .joinToString(" ")
    if (dialogueSample.isEmpty()) return
    val hasRealLetters = dialogueSample.any { it.isLetter() }
    val questionBurst = Regex("""\?{4,}""").containsMatchIn(dialogueSample) ||
        dialogueSample.count { it == '\uFFFD' } >= 3
    if (!hasRealLetters && questionBurst) {
        throw SubtitlePipelineException(
            stage = SubtitlePipelineStage.ENCODING,
            code = SubtitleErrorCode.ENCODING_TRUNCATED_OR_CORRUPT,
            userMessage = "ملف الترجمة يحتوي على أحرف تالفة غير قابلة للقراءة"
        )
    }
}

/**
 * Normalizes decoded subtitle text into clean UTF-8 bytes (with UTF-8 BOM for SRT/ASS/SSA
 * so Media3 and external subtitle parsers handle Arabic/Unicode cues reliably while preserving
 * Arabic bidirectional formatting marks on dialogue lines).
 */
internal fun normalizeSubtitleForStorage(
    bytes: ByteArray,
    extension: String,
    preferArabicLegacy: Boolean = false
): ByteArray {
    val decoded = decodeSubtitleBytes(bytes, preferArabicLegacy)
        .trimStart('\uFEFF')
        .replace("\r\n", "\n")
        .replace('\r', '\n')
    val isVtt = extension.equals("vtt", ignoreCase = true)
    val isAss = extension.equals("ass", ignoreCase = true) ||
        extension.equals("ssa", ignoreCase = true) ||
        isAssDialogueText(decoded)
    val converted = if (!isVtt && !isAss) {
        convertLegacySubToSrtIfApplicable(decoded) ?: decoded
    } else decoded

    val rawLines = converted.lines()
    val normalized = rawLines.indices.joinToString("\n") { idx ->
        val line = rawLines[idx]
        when {
            isAss -> line
            SrtSubtitleParser.isTimingLine(line) -> {
                if (isVtt) cleanTimestampLine(line) else SrtSubtitleParser.normalizeSrtTimingLine(line)
            }
            !isVtt && idx + 1 < rawLines.size &&
                SrtSubtitleParser.isCueIndexLine(line) &&
                SrtSubtitleParser.isTimingLine(rawLines[idx + 1]) -> {
                cleanTimestampLine(line)
            }
            else -> line
        }
    }
    val utf8Body = normalized.toByteArray(Charsets.UTF_8)
    return if (isVtt) {
        utf8Body
    } else {
        UTF8_BOM + utf8Body
    }
}

internal fun hasRenderableSubtitleCues(
    bytes: ByteArray,
    extension: String,
    preferArabicLegacy: Boolean = false
): Boolean = runCatching {
    extractPreviewLines(
        bytes = bytes,
        extension = extension,
        maxCues = 2,
        preferArabicLegacy = preferArabicLegacy
    ).isNotEmpty()
}.getOrDefault(false)

internal fun detectSubtitleFormat(bytes: ByteArray, preferArabicLegacy: Boolean = false): String? {
    if (isHtmlOrCloudflarePayload(bytes)) return null
    val decodedText = runCatching { decodeSubtitleBytes(bytes, preferArabicLegacy) }.getOrNull() ?: return null
    val text = decodedText.trimStart('\uFEFF', ' ', '\t', '\n', '\r')
        .replace("\r\n", "\n")
        .replace('\r', '\n')
    if (isAssDialogueText(text)) {
        val isLegacySsa = Regex("""(?im)^\s*ScriptType:\s*v4\.00\s*$""").containsMatchIn(text)
        return if (isLegacySsa) "ssa" else "ass"
    }
    val hasCue = hasSubtitleTimestampLine(text)
    if (hasCue) {
        return if (text.startsWith("WEBVTT", ignoreCase = true)) "vtt" else "srt"
    }
    if (convertLegacySubToSrtIfApplicable(text) != null) return "srt"
    return null
}

internal fun isHtmlOrCloudflarePayload(bytes: ByteArray, contentType: String? = null): Boolean {
    val mime = contentType?.substringBefore(';')?.trim()?.lowercase(Locale.ROOT).orEmpty()
    if (mime == "text/html" || mime == "application/xhtml+xml") return true
    val head = runCatching {
        String(bytes, 0, minOf(bytes.size, 4096), Charsets.UTF_8)
    }.getOrDefault("")
        .replace("\u0000", "")
        .trimStart('\uFEFF', ' ', '\t', '\n', '\r')
        .lowercase(Locale.ROOT)
    if (head.startsWith("<!doctype html") ||
        head.startsWith("<html") ||
        head.startsWith("<head") ||
        head.startsWith("<body") ||
        head.startsWith("<script")
    ) return true
    val looksLikeCloudflareChallenge = head.contains("just a moment...") ||
        head.contains("cf-browser-verification") ||
        head.contains("attention required! | cloudflare") ||
        head.contains("enable javascript and cookies to continue")
    if (!looksLikeCloudflareChallenge) return false
    // Real English subtitles can contain "Just a moment..." in early dialogue lines.
    // Only reject as Cloudflare when no subtitle timing/dialogue structure exists.
    return !hasSubtitleTimestampLine(head) && !isAssDialogueText(head)
}

internal fun validateSubtitleDownloadResponse(
    contentType: String?,
    bytes: ByteArray,
    providerName: String = "مزود الترجمة"
) {
    require(bytes.isNotEmpty()) { "ملف الترجمة فارغ" }
    unsupportedArchiveTypeMessage(bytes)?.let { error(it) }
    val mime = contentType?.substringBefore(';')?.trim()?.lowercase(Locale.ROOT).orEmpty()
    if (isHtmlOrCloudflarePayload(bytes, mime)) {
        error(
            "تم حجب تنزيل الترجمة من $providerName بواسطة حماية Cloudflare أو صفحة HTML غير صالحة. جرّب نتيجة أخرى أو تحقّق من مفتاح API."
        )
    }
    val trimmedHead = runCatching {
        String(bytes, 0, minOf(bytes.size, 2048), Charsets.UTF_8)
    }.getOrDefault("").trimStart('\uFEFF', ' ', '\t', '\n', '\r')
    if (mime.contains("json") || (trimmedHead.startsWith("{") && !trimmedHead.startsWith("{1}"))) {
        val text = runCatching { String(bytes, Charsets.UTF_8) }.getOrDefault("")
        val apiObj = runCatching { JSONObject(text) }.getOrNull()
        if (apiObj != null && (mime.contains("json") || apiObj.has("error") || apiObj.has("message") || apiObj.has("status"))) {
            val apiMsg = apiObj.optString("error").ifBlank { apiObj.optString("message") }
                .takeIf { it.isNotBlank() }
            error(apiMsg ?: "أعاد $providerName استجابة JSON بدلاً من ملف الترجمة.")
        }
    }
    val looksZip = bytes.size > 3 && bytes[0] == 0x50.toByte() && bytes[1] == 0x4b.toByte()
    val looksGzip = bytes.size > 2 && bytes[0] == 0x1f.toByte() && bytes[1] == 0x8b.toByte()
    if (mime.isNotBlank()) {
        val allowedMime = mime == "application/zip" ||
            mime == "application/x-zip-compressed" ||
            mime == "application/x-zip" ||
            mime == "application/x-gzip" ||
            mime == "application/gzip" ||
            mime == "application/x-subrip" ||
            mime == "application/srt" ||
            mime == "application/x-subtitles" ||
            mime == "application/octet-stream" ||
            mime.startsWith("text/") ||
            mime.contains("subrip") ||
            mime.contains("subtitle")
        if (!allowedMime && !looksZip && !looksGzip) {
            error("نوع استجابة التنزيل من $providerName غير صالح ($mime).")
        }
        if ((mime == "application/zip" || mime == "application/x-zip-compressed" || mime == "application/x-zip") &&
            !looksZip &&
            !looksGzip &&
            detectSubtitleFormat(bytes, preferArabicLegacy = true) == null &&
            detectSubtitleFormat(bytes, preferArabicLegacy = false) == null
        ) {
            error("أعاد $providerName نوع application/zip لكن محتوى الأرشيف غير صالح.")
        }
    }
}

/** Strict content/extension check shared by the cache writer and unit tests. */
internal fun isValidSubtitlePayload(
    bytes: ByteArray,
    extension: String,
    preferArabicLegacy: Boolean = false
): Boolean {
    if (extension !in setOf("srt", "ass", "ssa", "vtt") ||
        bytes.isEmpty() || bytes.size > 8 * 1024 * 1024
    ) return false
    if (isHtmlOrCloudflarePayload(bytes)) return false

    val detected = detectSubtitleFormat(bytes, preferArabicLegacy) ?: return false
    return detected == extension
}

/**
 * Extracts timestamped cue lines for preview; blocks lacking a valid timing line
 * (such as headers, notes, or stray text) are strictly excluded.
 */
internal fun extractPreviewLines(
    bytes: ByteArray,
    extension: String,
    maxCues: Int = 5,
    preferArabicLegacy: Boolean = false
): List<String> {
    val decoded = decodeSubtitleBytes(bytes, preferArabicLegacy)
    val blocks = SrtSubtitleParser.splitBlocks(decoded, extension)
    val markup = Regex("""<[^>]+>|\{\\[^}]*\}|\\[NnHh]""")
    return blocks.asSequence()
        .mapNotNull { block ->
            val lines = block.lines().map { it.trim() }.filter { it.isNotEmpty() }
            val timingIdx = SrtSubtitleParser.timingLineIndex(lines)
            if (timingIdx < 0) return@mapNotNull null
            val timing = SrtSubtitleParser.cleanTimingLine(lines[timingIdx])
                .substringBefore("-->")
                .trim()
            val text = lines.drop(timingIdx + 1)
                .joinToString(" ") { line ->
                    val readable = line
                        .replace(Regex("""\\[Nn]"""), " ")
                        .replace(Regex("""\\[Hh]"""), " ")
                    markup.replace(readable, "").trim()
                }
                .trim()
            if (text.isBlank()) null else "[$timing] $text"
        }
        .take(maxCues.coerceIn(1, 12))
        .toList()
}

class OnlineSubtitleRepository internal constructor(
    context: Context,
    private val vault: NetworkCredentialVault,
    private val client: OkHttpClient,
    private val subf2mProvider: Subf2mSubtitleProvider,
    private val credentialOverride: ((String) -> Pair<String, String>?)? = null
) {
    constructor(context: Context, vault: NetworkCredentialVault) : this(
        context = context,
        vault = vault,
        client = defaultHttpClient(),
        subf2mProvider = Subf2mSubtitleProvider()
    )

    private fun loadSlot(slot: String): Pair<String, String>? =
        credentialOverride?.invoke(slot) ?: vault.load(slot)

    private val app = context.applicationContext
    // Download redirects are followed manually so every hop is checked before
    // connecting and credentials are never forwarded to a different host.
    private val tvMazeEpisodeGuideProvider = TvMazeEpisodeGuideProvider()
    private val downloadClient = client.newBuilder()
        .followRedirects(false)
        .followSslRedirects(false)
        .build()
    private val publicSearchCache = SubtitleSearchResultCache(12)
    private val automaticSearchCache = SubtitleSearchResultCache(12)
    // Coalesce simultaneous identical searches so guest-provider quotas are not wasted.
    private val automaticSearchInFlight = ConcurrentHashMap<String, FutureTask<List<OnlineSubtitle>>>()
    private data class CachedOpenSubtitlesToken(val value: String, val expiresAtMs: Long)
    private val tokenLock = Any()
    @Volatile private var cachedOpenSubtitlesToken: CachedOpenSubtitlesToken? = null

    /** Fetches a separately sourced, exact-title TV episode guide; does not affect subtitle providers. */
    fun searchTvEpisodeGuide(title: String, forceRefresh: Boolean = false): TvEpisodeGuide? {
        val cleaned = SubtitleQueryCleaner.clean(title)
        require(cleaned.title.isNotBlank()) { "أدخل اسم المسلسل أولاً" }
        return tvMazeEpisodeGuideProvider.search(cleaned.title, cleaned.year, forceRefresh)
    }

    fun saveCredentials(apiKey: String, username: String, password: String) {
        require(apiKey.isNotBlank() && username.isNotBlank() && password.isNotBlank())
        vault.save(KEY_SLOT, apiKey.trim(), "")
        vault.save(USER_SLOT, username.trim(), password)
        cachedOpenSubtitlesToken = null
        automaticSearchCache.clear()
        publicSearchCache.clear()
    }

    fun hasCredentials(): Boolean = runCatching {
        val key = loadSlot(KEY_SLOT)?.first
        val user = loadSlot(USER_SLOT)
        !key.isNullOrBlank() && !user?.first.isNullOrBlank() && !user?.second.isNullOrBlank()
    }.getOrDefault(false)

    fun hasSubdlKey(): Boolean = runCatching {
        !loadSlot(SUBDL_KEY_SLOT)?.first.isNullOrBlank()
    }.getOrDefault(false)

    fun hasWebsiteKey(): Boolean = runCatching {
        !loadSlot(WEBSITE_KEY_SLOT)?.first.isNullOrBlank()
    }.getOrDefault(false)

    fun saveProviderApiKeys(subdlKey: String, websiteKey: String) {
        if (subdlKey.isNotBlank()) vault.save(SUBDL_KEY_SLOT, subdlKey.trim(), "api-key")
        if (websiteKey.isNotBlank()) vault.save(WEBSITE_KEY_SLOT, websiteKey.trim(), "api-key")
        automaticSearchCache.clear()
        publicSearchCache.clear()
    }

    /** Downloads (or reuses cached) subtitle and extracts clean cue lines for quick preview. */
    suspend fun previewSubtitleLines(subtitle: OnlineSubtitle, maxCues: Int = 5): List<String> =
        withContext(Dispatchers.IO) {
            val uri = download(subtitle)
            val path = uri.path ?: error("تعذر الوصول إلى ملف المعاينة")
            val file = File(path)
            val preferArabic = SubtitleQueryCleaner.normalizeLanguage(subtitle.language) == "ar"
            val lines = extractPreviewLines(
                bytes = file.readBytes(),
                extension = file.extension,
                maxCues = maxCues,
                preferArabicLegacy = preferArabic
            )
            if (lines.isEmpty()) {
                error("تعذرت معاينة الترجمة: الملف لا يحتوي على مقاطع حوار بتوقيت صالح")
            }
            lines
        }

    /**
     * Searches a public guest endpoint first. No account, API key, or setup is required
     * for the user. The provider documents a small daily guest quota, so failures are
     * surfaced cleanly and can be retried later.
     */
    fun searchAutomatic(title: String, language: String, season: Int?, episode: Int?, mediaUri: Uri? = null): List<OnlineSubtitle> {
        val cleaned = SubtitleQueryCleaner.clean(title)
        require(cleaned.title.isNotBlank()) { "أدخل اسم الفيلم أو المسلسل" }
        val resolvedSeason = season ?: cleaned.season
        val resolvedEpisode = episode ?: cleaned.episode
        val providerTitle = cleaned.title + (cleaned.year?.let { " $it" } ?: "")
        val queryKey = buildString {
            append(providerTitle.trim().lowercase(Locale.ROOT))
            append("|s").append(resolvedSeason ?: 0).append("e").append(resolvedEpisode ?: 0)
            append("|").append(mediaUri?.toString().orEmpty())
        }

        // Share one network fan-out for simultaneous identical searches.
        // Each caller applies its own language filter to the combined results.
        val candidate = FutureTask {
            searchAutomaticUncached(queryKey, cleaned, resolvedSeason, resolvedEpisode, mediaUri)
        }
        // putIfAbsent is available on the minimum supported Android API (23), unlike
        // ConcurrentHashMap.computeIfAbsent, which was added to Android in API 24.
        val task = automaticSearchInFlight.putIfAbsent(queryKey, candidate) ?: candidate
        if (task === candidate) candidate.run()
        try {
            return SubtitleResultPolicy.rankAndFilter(
                results = task.get(),
                languageFilter = language,
                season = resolvedSeason,
                episode = resolvedEpisode,
                queryTitle = cleaned.title,
                queryYear = cleaned.year
            )
                .take(40)
                .map { it.copy(seasonNumber = resolvedSeason, episodeNumber = resolvedEpisode) }
        } catch (interrupted: InterruptedException) {
            Thread.currentThread().interrupt()
            throw java.io.IOException("تم إيقاف البحث عن الترجمة", interrupted)
        } catch (failed: ExecutionException) {
            val cause = failed.cause
            if (cause is Exception) throw cause
            throw SubtitlePipelineException(
                stage = SubtitlePipelineStage.SEARCH,
                code = SubtitleErrorCode.PROVIDER_CONNECTION_FAILED,
                userMessage = "تعذر البحث عن الترجمة",
                cause = cause
            )
        } finally {
            automaticSearchInFlight.remove(queryKey, task)
        }
    }

    private fun searchAutomaticUncached(
        queryKey: String,
        cleaned: CleanSubtitleQuery,
        season: Int?,
        episode: Int?,
        mediaUri: Uri?
    ): List<OnlineSubtitle> {
        automaticSearchCache.get(queryKey)?.let { return it }

        val providerSeason = season ?: if (episode != null) 1 else null
        var anyProviderSucceeded = false
        val failures = mutableListOf<Throwable>()

        // 1. SubDL (primary when API key is configured).
        val subdlKey = runCatching { loadSlot(SUBDL_KEY_SLOT)?.first }
            .getOrNull()?.takeIf { it.isNotBlank() }
        val primaryResults = if (subdlKey != null) {
            val attempt = runCatching {
                searchSubDlComprehensive(cleaned, providerSeason, episode, mediaUri, subdlKey)
            }
            attempt.onSuccess { anyProviderSucceeded = true }
            attempt.onFailure { err ->
                failures += err
                SubtitleErrorMapper.logFailure(
                    stage = SubtitlePipelineStage.SEARCH,
                    error = err,
                    provider = SUBDL_PROVIDER,
                    detail = "title=${cleaned.title}"
                )
            }
            attempt.getOrDefault(emptyList())
        } else {
            emptyList()
        }

        val hasPrimaryConfirmedCoverage = SubtitleResultPolicy.hasConfirmedBilingualCoverage(
            results = primaryResults,
            season = season,
            episode = episode,
            queryTitle = cleaned.title,
            queryYear = cleaned.year
        )

        // 2. SubF2M (queried whenever SubDL is unconfigured, failed, or lacks confirmed AR+EN coverage).
        val imdbId = if (!hasPrimaryConfirmedCoverage && subdlKey != null && (season != null || episode != null)) {
            runCatching { searchSubDlTvIdentity(cleaned.title, cleaned.year, subdlKey, "tv") }.getOrNull()
        } else {
            null
        }
        val backupResults = if (!hasPrimaryConfirmedCoverage) {
            val attempt = runCatching {
                subf2mProvider.search(cleaned.title, cleaned.year, providerSeason, episode, imdbId)
            }
            attempt.onSuccess { anyProviderSucceeded = true }
            attempt.onFailure { err ->
                failures += err
                SubtitleErrorMapper.logFailure(
                    stage = SubtitlePipelineStage.SEARCH,
                    error = err,
                    provider = SUBF2M_PROVIDER,
                    detail = "title=${cleaned.title}"
                )
            }
            attempt.getOrDefault(emptyList())
        } else {
            emptyList()
        }

        val combinedSoFar = SubtitleResultPolicy.combineCandidates(primaryResults, backupResults)
        val hasBackupConfirmedCoverage = SubtitleResultPolicy.hasConfirmedBilingualCoverage(
            results = combinedSoFar,
            season = season,
            episode = episode,
            queryTitle = cleaned.title,
            queryYear = cleaned.year
        )

        // 3. Public subtitle index (subtitles.website) when confirmed AR+EN coverage is still incomplete.
        val publicResults = if (!hasBackupConfirmedCoverage) {
            val attempt = runCatching { searchPublic(cleaned.title, cleaned.year, providerSeason, episode) }
            attempt.onSuccess { anyProviderSucceeded = true }
            attempt.onFailure { err ->
                failures += err
                SubtitleErrorMapper.logFailure(
                    stage = SubtitlePipelineStage.SEARCH,
                    error = err,
                    provider = PUBLIC_PROVIDER,
                    detail = "title=${cleaned.title}"
                )
            }
            attempt.getOrDefault(emptyList())
        } else {
            emptyList()
        }

        // 4. OpenSubtitles (optional legacy/user-configured credentials) as additional fallback.
        val afterPublic = SubtitleResultPolicy.combineCandidates(combinedSoFar, publicResults)
        val openSubResults = if (hasCredentials() &&
            !SubtitleResultPolicy.hasConfirmedBilingualCoverage(afterPublic, season, episode, cleaned.title, cleaned.year)
        ) {
            val attempt = runCatching {
                search(cleaned.title, "ar,en", providerSeason, episode, mediaUri, imdbId)
            }
            attempt.onSuccess { anyProviderSucceeded = true }
            attempt.onFailure { err ->
                failures += err
                SubtitleErrorMapper.logFailure(
                    stage = SubtitlePipelineStage.SEARCH,
                    error = err,
                    provider = "opensubtitles",
                    detail = "title=${cleaned.title}"
                )
            }
            attempt.getOrDefault(emptyList())
        } else {
            emptyList()
        }

        val combined = SubtitleResultPolicy.combineCandidates(afterPublic, openSubResults)
        if (combined.isEmpty() && failures.isNotEmpty()) {
            val authOrQuota = failures.firstOrNull {
                it is SubtitleHttpException && it.statusCode in setOf(401, 403, 429)
            }
            if (!anyProviderSucceeded || authOrQuota != null) {
                val chosen = authOrQuota ?: failures.last()
                if (chosen is Exception) throw chosen
                throw SubtitlePipelineException(
                    stage = SubtitlePipelineStage.SEARCH,
                    code = SubtitleErrorCode.PROVIDER_CONNECTION_FAILED,
                    userMessage = "تعذر الاتصال بخدمات الترجمة",
                    cause = chosen
                )
            }
        }
        automaticSearchCache.put(queryKey, combined)
        return combined
    }

    private fun searchSubDlComprehensive(
        cleaned: CleanSubtitleQuery,
        season: Int?,
        episode: Int?,
        mediaUri: Uri?,
        subdlKey: String
    ): List<OnlineSubtitle> {
        val collected = mutableListOf<List<OnlineSubtitle>>()
        var anyCallSucceeded = false
        var lastError: Throwable? = null

        val exactFileAttempt = runCatching {
            searchSubDlFilename(mediaUri, season, episode, subdlKey)
        }
        if (exactFileAttempt.isSuccess) {
            collected += exactFileAttempt.getOrDefault(emptyList())
        } else {
            SubtitleErrorMapper.logFailure(
                stage = SubtitlePipelineStage.SEARCH,
                error = exactFileAttempt.exceptionOrNull()!!,
                provider = SUBDL_PROVIDER,
                detail = "filenameSearch"
            )
        }

        val isTv = season != null || episode != null
        val aliasVariants = SubtitleTitleMatcher.expandSearchAliases(cleaned.title)
        val yearCandidates = if (cleaned.year != null) listOf(cleaned.year, null) else listOf(null)

        outer@ for (queryVariant in aliasVariants) {
            for (yearCandidate in yearCandidates) {
                val variantAttempt = runCatching {
                    SubtitleResultPolicy.withEpisodeFallback(
                        season,
                        episode,
                        episodeSearch = {
                            searchSubDl(
                                title = queryVariant,
                                language = "ar,en",
                                season = season,
                                episode = episode,
                                year = yearCandidate,
                                apiKey = subdlKey,
                                tvSearch = isTv,
                                originalQueryTitle = cleaned.title,
                                originalQueryYear = cleaned.year
                            )
                        },
                        titleSearch = {
                            searchSubDl(
                                title = queryVariant,
                                language = "ar,en",
                                season = null,
                                episode = null,
                                year = yearCandidate,
                                apiKey = subdlKey,
                                tvSearch = isTv,
                                originalQueryTitle = cleaned.title,
                                originalQueryYear = cleaned.year
                            )
                        },
                        shouldFallback = { results ->
                            !SubtitleResultPolicy.hasConfirmedBilingualCoverage(
                                results = results,
                                season = season,
                                episode = episode,
                                queryTitle = cleaned.title,
                                queryYear = cleaned.year
                            )
                        }
                    )
                }
                if (variantAttempt.isSuccess) {
                    anyCallSucceeded = true
                    collected += variantAttempt.getOrDefault(emptyList())
                    val merged = SubtitleResultPolicy.combineCandidates(collected)
                    if (SubtitleResultPolicy.hasConfirmedBilingualCoverage(
                            results = merged,
                            season = season,
                            episode = episode,
                            queryTitle = cleaned.title,
                            queryYear = cleaned.year
                        )
                    ) {
                        break@outer
                    }
                } else {
                    val err = variantAttempt.exceptionOrNull()!!
                    lastError = err
                    if (err is SubtitleHttpException && err.statusCode in setOf(401, 403, 429)) {
                        throw err
                    }
                }
            }
        }

        val finalMerged = SubtitleResultPolicy.combineCandidates(collected)
        if (finalMerged.isEmpty() && !anyCallSucceeded && lastError != null) {
            throw lastError!!
        }
        return finalMerged
    }

    private fun searchPublic(
        title: String,
        year: Int?,
        season: Int?,
        episode: Int?
    ): List<OnlineSubtitle> {
        require(title.isNotBlank()) { "أدخل اسم الفيلم أو المسلسل" }
        val cleanTitle = title.trim().take(150)
        val expandedTitles = SubtitleTitleMatcher.expandSearchAliases(cleanTitle)
        val candidates = buildList {
            for ((idx, variant) in expandedTitles.withIndex()) {
                if (idx == 0 && year != null) {
                    add(SubtitleQueryCleaner.appendEpisodeIfMissing("$variant $year", season, episode))
                }
                add(SubtitleQueryCleaner.appendEpisodeIfMissing(variant, season, episode))
                if (season != null || episode != null) add(variant)
            }
        }.map { it.trim() }.filter { it.isNotBlank() }.distinctBy { it.lowercase(Locale.ROOT) }.take(6)

        val failures = mutableListOf<Exception>()
        val candidateResults = mutableListOf<List<OnlineSubtitle>>()
        var anySucceeded = false
        for (query in candidates) {
            val result = runCatching { searchPublicQuery(query, cleanTitle, year, season, episode) }
            if (result.isSuccess) {
                anySucceeded = true
                candidateResults += result.getOrDefault(emptyList())
                val merged = SubtitleResultPolicy.combineCandidates(candidateResults)
                if (SubtitleResultPolicy.hasConfirmedBilingualCoverage(merged, season, episode, cleanTitle, year)) {
                    break
                }
            } else {
                val failure = result.exceptionOrNull() ?: continue
                if (failure !is Exception) throw failure
                failures += failure
                SubtitleErrorMapper.logFailure(
                    stage = SubtitlePipelineStage.SEARCH,
                    error = failure,
                    provider = PUBLIC_PROVIDER,
                    detail = "query=$query"
                )
                if (failure is SubtitleHttpException &&
                    failure.statusCode in setOf(401, 403, 429)
                ) throw failure
            }
        }
        if (candidateResults.isEmpty() && !anySucceeded && failures.isNotEmpty()) {
            throw failures.last()
        }
        return SubtitleResultPolicy.combineCandidates(candidateResults)
    }

    private fun searchPublicQuery(
        query: String,
        originalTitle: String = query,
        queryYear: Int? = null,
        season: Int? = null,
        episode: Int? = null
    ): List<OnlineSubtitle> {
        val cacheKey = query.lowercase(Locale.ROOT)
        val cached = publicSearchCache.get(cacheKey)
        if (cached != null) return cached
        val url = Uri.parse("$PUBLIC_API/search/subtitles").buildUpon()
            .appendQueryParameter("title", query)
            .build().toString()
        val request = Request.Builder().url(url)
            .header("User-Agent", AGENT).header("Accept", "application/json")
            .apply {
                val bearer = loadSlot(WEBSITE_KEY_SLOT)?.first
                if (!bearer.isNullOrBlank()) header("Authorization", "Bearer $bearer")
            }.get().build()
        val data = execute(request).optJSONArray("data") ?: return emptyList()
        val requestedType = if (season != null || episode != null) "tv" else "any"
        val parsed = buildList {
            for (index in 0 until data.length()) {
                val item = data.optJSONObject(index) ?: continue
                val id = item.optString("id").takeIf { it.isNotBlank() } ?: continue
                val format = SubtitleProviderResultParser.format(item.optString("format"))
                    ?: SubtitleProviderResultParser.format(item.optString("release").substringAfterLast('.', ""))
                    ?: "srt"
                val languageValue = item.opt("language")
                val languageCode = when (languageValue) {
                    is JSONObject -> languageValue.optString("code", "en")
                    null -> "en"
                    else -> languageValue.toString()
                }
                val filmTitle = item.optString("film_title")
                    .ifBlank { item.optString("title") }
                    .ifBlank { item.optString("movie_name") }
                val releaseText = SubtitleProviderResultParser.release(
                    item.optString("release"),
                    filmTitle.ifBlank { "Subtitle" }
                )
                val itemYear = item.optInt("year", 0).takeIf { it in 1888..2100 }
                val eval = SubtitleTitleMatcher.evaluate(
                    queryTitle = originalTitle,
                    candidateTitle = filmTitle.ifBlank { SubtitleQueryCleaner.clean(releaseText).title.ifBlank { releaseText } },
                    queryYear = queryYear,
                    candidateYear = itemYear,
                    requestedMediaType = requestedType,
                    alternateCandidateTitles = listOfNotNull(releaseText.takeIf { it.isNotBlank() }),
                    allowProviderCrossScriptCandidate = true
                )
                if (!eval.isAcceptableCandidate) continue

                val rawDownloadUrl = item.optString("download_url").trim()
                    .takeIf { it.isNotBlank() }
                    ?.let { raw ->
                        when {
                            raw.startsWith("https://") -> raw
                            raw.startsWith("//") -> "https:$raw"
                            raw.startsWith("/strapi/") -> "https://$PUBLIC_HOST$raw"
                            raw.startsWith("/") -> "$PUBLIC_BASE$raw"
                            else -> "$PUBLIC_BASE/${raw.trimStart('/')}"
                        }
                    }
                    ?.takeIf { isSafeSubtitleDownloadUrl(it, PUBLIC_HOST) }
                add(
                    OnlineSubtitle(
                        fileId = 0L,
                        language = SubtitleProviderResultParser.language(languageCode),
                        release = releaseText,
                        downloads = SubtitleProviderResultParser.downloadCount(
                            item.optInt("downloads", item.optInt("download_count", 0))
                        ),
                        format = format,
                        sourceId = id,
                        provider = PUBLIC_PROVIDER,
                        downloadUrl = rawDownloadUrl,
                        matchScore = eval.score,
                        matchConfidence = eval.confidence,
                        matchedTitle = filmTitle.takeIf { it.isNotBlank() },
                        candidateYear = itemYear
                    )
                )
            }
        }.distinctBy { it.sourceId }.take(40)
        publicSearchCache.put(cacheKey, parsed)
        return parsed
    }

    /**
     * Downloads on IO and keeps the active OkHttp call cancellable until its body
     * has been fully consumed, so the player's Cancel action closes a blocked read.
     */
    suspend fun download(subtitle: OnlineSubtitle): Uri = withContext(Dispatchers.IO) {
        val preferArabic = SubtitleQueryCleaner.normalizeLanguage(subtitle.language) == "ar"
        when (subtitle.provider) {
            PUBLIC_PROVIDER -> downloadPublic(subtitle)
            SUBDL_PROVIDER -> downloadSubDl(subtitle)
            SUBF2M_PROVIDER -> downloadSubF2m(subtitle)
            "opensubtitles" -> if (subtitle.fileId > 0L && hasCredentials()) {
                downloadOpenSubtitles(subtitle.fileId, preferArabic)
            } else {
                throw SubtitlePipelineException(
                    stage = SubtitlePipelineStage.DOWNLOAD,
                    code = SubtitleErrorCode.DOWNLOAD_LINK_UNAVAILABLE,
                    userMessage = "رابط التنزيل غير متاح حالياً أو منتهي الصلاحية",
                    provider = subtitle.provider
                )
            }
            else -> throw SubtitlePipelineException(
                stage = SubtitlePipelineStage.DOWNLOAD,
                code = SubtitleErrorCode.DOWNLOAD_LINK_UNAVAILABLE,
                userMessage = "مزود الترجمة لهذا الملف غير مدعوم",
                provider = subtitle.provider
            )
        }
    }

    suspend fun download(fileId: Long): Uri = withContext(Dispatchers.IO) {
        if (fileId > 0L && hasCredentials()) {
            downloadOpenSubtitles(fileId, preferArabic = false)
        } else {
            throw SubtitlePipelineException(
                stage = SubtitlePipelineStage.DOWNLOAD,
                code = SubtitleErrorCode.DOWNLOAD_LINK_UNAVAILABLE,
                userMessage = "رابط التنزيل غير متاح حالياً؛ أعد البحث عبر المزودين الحاليين"
            )
        }
    }

    private suspend fun downloadPublic(subtitle: OnlineSubtitle): Uri {
        require(subtitle.sourceId.matches(Regex("[A-Za-z0-9_-]{1,128}"))) {
            "معرّف الترجمة غير صالح"
        }
        val dir = File(app.cacheDir, "online-subtitles").apply { mkdirs() }
        val cachePrefix = "subtitle-public-${subtitleCacheToken(subtitle.sourceId)}"
        findReusableCachedSubtitle(dir, cachePrefix)?.let { return Uri.fromFile(it) }

        val endpoint = "$PUBLIC_API/search/download/${subtitle.sourceId}"
        val request = Request.Builder().url(endpoint)
            .header("User-Agent", AGENT)
            .header("Accept", "application/json")
            .apply {
                val bearer = loadSlot(WEBSITE_KEY_SLOT)?.first
                if (!bearer.isNullOrBlank()) header("Authorization", "Bearer $bearer")
            }.get().build()
        val apiPayload = try {
            executeDownloadApi(request)
        } catch (apiFailure: Exception) {
            val fallbackUrl = subtitle.downloadUrl?.takeIf { isSafeSubtitleDownloadUrl(it, PUBLIC_HOST) }
            val isQuotaOrAuth = apiFailure is SubtitleHttpException &&
                apiFailure.statusCode in setOf(401, 403, 429)
            if (fallbackUrl == null || isQuotaOrAuth) throw apiFailure
            null
        }
        val downloadPath = if (apiPayload != null) {
            apiPayload.optString("download_url")
                .ifBlank { apiPayload.optJSONObject("data")?.optString("download_url").orEmpty() }
                .ifBlank { apiPayload.optString("url") }
                .ifBlank { apiPayload.optString("link") }
                .takeIf { it.isNotBlank() } ?: throw SubtitlePipelineException(
                stage = SubtitlePipelineStage.DOWNLOAD,
                code = SubtitleErrorCode.DOWNLOAD_LINK_UNAVAILABLE,
                userMessage = "لم توفر الخدمة رابط تنزيل للترجمة",
                provider = PUBLIC_PROVIDER
            )
        } else {
            requireNotNull(subtitle.downloadUrl)
        }
        val downloadUri = when {
            downloadPath.startsWith("https://") -> Uri.parse(downloadPath)
            downloadPath.startsWith("//") -> Uri.parse("https:$downloadPath")
            downloadPath.startsWith("/strapi/") -> Uri.parse("https://$PUBLIC_HOST$downloadPath")
            downloadPath.startsWith("/") -> Uri.parse("$PUBLIC_BASE$downloadPath")
            else -> Uri.parse("$PUBLIC_BASE/${downloadPath.trimStart('/')}")
        }
        require(isTrustedHttpsHost(downloadUri, PUBLIC_HOST)) {
            "رابط تنزيل الترجمة غير آمن"
        }
        val downloadRequest = Request.Builder().url(downloadUri.toString())
            .header("User-Agent", AGENT)
            .header("Accept", "*/*")
            .apply {
                val bearer = loadSlot(WEBSITE_KEY_SLOT)?.first
                if (!bearer.isNullOrBlank()) header("Authorization", "Bearer $bearer")
            }.get().build()
        return withDownloadResponse(downloadRequest, PUBLIC_HOST) { response ->
            require(isTrustedHttpsUrl(response.request.url.toString(), PUBLIC_HOST)) {
                "حوّل مزود الترجمة التنزيل إلى نطاق غير موثوق"
            }
            val contentType = response.header("Content-Type")
            val rawBytes = response.body?.byteStream()?.use(::readBounded) ?: byteArrayOf()
            if (!response.isSuccessful) {
                if (isHtmlOrCloudflarePayload(rawBytes, contentType)) {
                    throw SubtitleHttpException(
                        response.code,
                        "تم حجب تنزيل الترجمة بواسطة حماية Cloudflare (HTTP ${response.code})."
                    )
                }
                throw SubtitleHttpException(
                    response.code,
                    if (response.code in listOf(404, 410)) {
                        "رابط التنزيل غير متاح حالياً أو منتهي الصلاحية"
                    } else {
                        "تعذر تنزيل الترجمة (HTTP ${response.code})"
                    }
                )
            }
            val bytes = unwrapGzipIfNeeded(rawBytes)
            validateSubtitleDownloadResponse(contentType, bytes, "subtitles.website")
            val preferArabic = SubtitleQueryCleaner.normalizeLanguage(subtitle.language) == "ar"
            val target = if (bytes.isZip()) {
                extract(
                    bytes = bytes,
                    dir = dir,
                    id = 0L,
                    outputPrefix = cachePrefix,
                    preferredFormat = subtitle.format,
                    preferArabicLegacy = preferArabic,
                    seasonNumber = subtitle.seasonNumber,
                    episodeNumber = subtitle.episodeNumber,
                    expectedTitle = subtitle.matchedTitle ?: subtitle.release
                )
            } else {
                val ext = detect(bytes, preferArabic) ?: run {
                    decodeSubtitleBytes(bytes, preferArabic)
                    throw SubtitlePipelineException(
                        stage = SubtitlePipelineStage.PARSING,
                        code = SubtitleErrorCode.NO_VALID_SUBTITLE_CUES,
                        userMessage = "محتوى ملف الترجمة غير صالح: لا يحتوي على أسطر توقيت صالحة",
                        provider = PUBLIC_PROVIDER
                    )
                }
                val normalized = normalizeSubtitleForStorage(bytes, ext, preferArabic)
                if (!hasRenderableSubtitleCues(normalized, ext, preferArabic)) {
                    throw SubtitlePipelineException(
                        stage = SubtitlePipelineStage.PARSING,
                        code = SubtitleErrorCode.NO_VALID_SUBTITLE_CUES,
                        userMessage = "محتوى ملف الترجمة غير صالح: لا يحتوي على أسطر توقيت صالحة",
                        provider = PUBLIC_PROVIDER
                    )
                }
                writeSubtitleAtomically(dir, "$cachePrefix.$ext", normalized, preferArabic)
            }
            require(target.length() in 1..MAX_BYTES.toLong()) { "حجم ملف الترجمة غير صالح" }
            Uri.fromFile(target)
        }
    }

    /**
     * Resolves the movie or TV show's IMDb id through SubDL's documented v2 title search,
     * using flexible title/alias matching and treating year only as a tie-breaker.
     */
    private fun searchSubDlTvIdentity(
        title: String, year: Int?, apiKey: String, mediaType: String = "tv"
    ): String? {
        val queries = SubtitleTitleMatcher.expandSearchAliases(title).take(3)
        for (query in queries) {
            val url = Uri.parse(SUBDL_V2_MOVIES_API).buildUpon()
                .appendQueryParameter("q", query.take(180))
                .appendQueryParameter("type", mediaType)
                .build().toString()
            val payload = runCatching {
                execute(
                    Request.Builder().url(url)
                        .header("Authorization", "Bearer $apiKey")
                        .header("User-Agent", AGENT)
                        .header("Accept", "application/json")
                        .get().build()
                )
            }.getOrNull() ?: continue
            val results = payload.optJSONArray("results") ?: continue
            SubtitleProviderResultParser.subDlBestImdbId(results, title, year, mediaType)
                ?.let { return it }
        }
        return null
    }

    private suspend fun downloadSubF2m(subtitle: OnlineSubtitle): Uri {
        val detailUrl = subtitle.downloadUrl ?: throw SubtitlePipelineException(
            stage = SubtitlePipelineStage.DOWNLOAD,
            code = SubtitleErrorCode.DOWNLOAD_LINK_UNAVAILABLE,
            userMessage = "رابط صفحة SubF2M غير متوفر؛ أعد البحث",
            provider = SUBF2M_PROVIDER
        )
        val directory = File(app.cacheDir, "online-subtitles").apply { mkdirs() }
        val prefix = "subtitle-subf2m-${subtitleCacheToken(subtitle.sourceId)}"
        findReusableCachedSubtitle(directory, prefix)?.let { return Uri.fromFile(it) }
        val rawBytes = subf2mProvider.download(detailUrl)
        val bytes = unwrapGzipIfNeeded(rawBytes)
        validateSubtitleDownloadResponse(null, bytes, "SubF2M")
        val preferArabic = SubtitleQueryCleaner.normalizeLanguage(subtitle.language) == "ar"
        val target = if (bytes.isZip()) {
            extract(
                bytes = bytes,
                dir = directory,
                id = 0L,
                outputPrefix = prefix,
                preferredFormat = subtitle.format,
                preferArabicLegacy = preferArabic,
                seasonNumber = subtitle.seasonNumber,
                episodeNumber = subtitle.episodeNumber,
                expectedTitle = subtitle.matchedTitle ?: subtitle.release
            )
        } else {
            val extension = detect(bytes, preferArabic) ?: run {
                decodeSubtitleBytes(bytes, preferArabic)
                throw SubtitlePipelineException(
                    stage = SubtitlePipelineStage.PARSING,
                    code = SubtitleErrorCode.NO_VALID_SUBTITLE_CUES,
                    userMessage = "محتوى ملف الترجمة غير صالح: لا يحتوي على أسطر توقيت صالحة",
                    provider = SUBF2M_PROVIDER
                )
            }
            val normalized = normalizeSubtitleForStorage(bytes, extension, preferArabic)
            if (!hasRenderableSubtitleCues(normalized, extension, preferArabic)) {
                throw SubtitlePipelineException(
                    stage = SubtitlePipelineStage.PARSING,
                    code = SubtitleErrorCode.NO_VALID_SUBTITLE_CUES,
                    userMessage = "محتوى ملف الترجمة غير صالح: لا يحتوي على أسطر توقيت صالحة",
                    provider = SUBF2M_PROVIDER
                )
            }
            writeSubtitleAtomically(directory, "$prefix.$extension", normalized, preferArabic)
        }
        require(target.length() in 1..MAX_BYTES.toLong()) { "حجم ملف الترجمة غير صالح" }
        return Uri.fromFile(target)
    }

    private fun searchSubDlFilename(
        mediaUri: Uri?,
        season: Int?,
        episode: Int?,
        apiKey: String
    ): List<OnlineSubtitle> {
        if (mediaUri == null || season == null || episode == null) return emptyList()
        val displayName = runCatching {
            app.contentResolver.query(
                mediaUri, arrayOf(OpenableColumns.DISPLAY_NAME), null, null, null
            )?.use { cursor ->
                if (cursor.moveToFirst()) {
                    val displayNameColumn = cursor.getColumnIndex(OpenableColumns.DISPLAY_NAME)
                    if (displayNameColumn >= 0) cursor.getString(displayNameColumn) else null
                } else null
            }
        }.getOrNull().orEmpty().ifBlank { mediaUri.lastPathSegment.orEmpty() }
        if (displayName.isBlank()) return emptyList()
        val parsed = SubtitleQueryCleaner.clean(displayName)
        if (parsed.season != season || parsed.episode != episode) return emptyList()

        val url = Uri.parse(SUBDL_V2_FILES_API).buildUpon()
            .appendQueryParameter("filename", displayName.take(240))
            .appendQueryParameter("languages", "AR,EN")
            .appendQueryParameter("type", "tv")
            .appendQueryParameter("subs_per_page", "30")
            .build().toString()
        val payload = execute(
            Request.Builder().url(url)
                .header("Authorization", "Bearer $apiKey")
                .header("User-Agent", AGENT)
                .header("Accept", "application/json")
                .get().build()
        )
        if (payload.has("status") && !payload.optBoolean("status")) {
            error(payload.optString("error").takeIf { it.isNotBlank() }
                ?: "رفضت خدمة SubDL v2 طلب مطابقة اسم الملف")
        }
        val identityResults = payload.optJSONArray("results")
        val firstIdentity = SubtitleProviderResultParser.evaluateSubDlResults(
            results = identityResults,
            title = parsed.title,
            year = parsed.year,
            mediaType = "tv"
        ).firstOrNull()
        if (firstIdentity != null && !firstIdentity.evaluation.isAcceptableCandidate) {
            return emptyList()
        }

        val match = payload.optJSONObject("match")
        if (match != null) {
            val matchedSeason = match.optInt("season", -1)
            val matchedEpisode = match.optInt("episode", -1)
            if (match.optBoolean("full_season") ||
                (matchedSeason > 0 && matchedSeason != season) ||
                (matchedEpisode > 0 && matchedEpisode != episode)
            ) return emptyList()
        }
        val matchedSeason = match?.optInt("season")?.takeIf { it > 0 }
        val matchedEpisode = match?.optInt("episode")?.takeIf { it > 0 }
        val subtitles = payload.optJSONArray("subtitles") ?: return emptyList()
        return buildList {
            for (index in 0 until subtitles.length()) {
                val item = subtitles.optJSONObject(index) ?: continue
                val parsedSubtitle = SubtitleProviderResultParser.subDlSubtitle(
                    url = item.optString("url"),
                    releaseName = item.optString("release_name").ifBlank { item.optString("name") },
                    languageCode = item.optString("lang").ifBlank { item.optString("language") },
                    formatName = item.optString("format"),
                    downloads = item.optInt("downloads"),
                    fallbackTitle = displayName,
                    providerSeason = item.optInt("season").takeIf { it > 0 } ?: matchedSeason,
                    providerEpisode = item.optInt("episode").takeIf { it > 0 } ?: item.optInt("episode_from").takeIf { it > 0 } ?: matchedEpisode,
                    providerEpisodeEnd = item.optInt("episode_end").takeIf { it > 0 },
                    fullSeasonPack = item.optBoolean("full_season") || match?.optBoolean("full_season") == true,
                    matchScore = firstIdentity?.evaluation?.score,
                    matchConfidence = firstIdentity?.evaluation?.confidence ?: SubtitleMatchConfidence.CONFIRMED,
                    matchedTitle = firstIdentity?.name,
                    candidateYear = firstIdentity?.year
                ) ?: continue
                add(parsedSubtitle)
            }
        }.distinctBy { it.sourceId }.take(40)
    }

    private fun searchSubDl(
        title: String,
        language: String,
        season: Int?,
        episode: Int?,
        year: Int?,
        apiKey: String,
        tvSearch: Boolean = season != null || episode != null,
        originalQueryTitle: String = title,
        originalQueryYear: Int? = year,
        sdId: Long? = null,
        imdbId: String? = null
    ): List<OnlineSubtitle> {
        val languages = language.split(',').map(SubtitleQueryCleaner::normalizeLanguage)
            .filter { it in setOf("ar", "en") }.joinToString(",") { it.uppercase(Locale.ROOT) }
        val requestedType = if (tvSearch || season != null || episode != null) "tv" else "any"
        val url = Uri.parse(SUBDL_API).buildUpon()
            .appendQueryParameter("api_key", apiKey)
            .apply {
                when {
                    sdId != null && sdId > 0L -> appendQueryParameter("sd_id", sdId.toString())
                    !imdbId.isNullOrBlank() -> appendQueryParameter("imdb_id", imdbId)
                    else -> {
                        appendQueryParameter("film_name", title.take(150))
                        if (year != null) appendQueryParameter("year", year.toString())
                    }
                }
                if (requestedType == "tv") appendQueryParameter("type", "tv")
            }
            .appendQueryParameter("languages", languages.ifBlank { "AR,EN" })
            .appendQueryParameter("subs_per_page", "30")
            .appendQueryParameter("unpack", "1")
            .apply {
                season?.let { appendQueryParameter("season_number", it.toString()) }
                episode?.let { appendQueryParameter("episode_number", it.toString()) }
            }.build().toString()

        val payload = execute(
            Request.Builder().url(url)
                .header("User-Agent", AGENT)
                .header("Accept", "application/json")
                .get().build()
        )
        if (payload.has("status") && !payload.optBoolean("status")) {
            val errText = payload.optString("error").trim()
            // SubDL returns status=false with "can't find movie or tv" when no match exists on that query!
            if (errText.contains("can't find", ignoreCase = true) ||
                errText.contains("not found", ignoreCase = true) ||
                errText.contains("no subtitles", ignoreCase = true)
            ) {
                return emptyList()
            }
            error(errText.ifBlank { "رفضت خدمة SubDL طلب البحث" })
        }

        val identityResults = payload.optJSONArray("results")
        val evaluatedCandidates = SubtitleProviderResultParser.evaluateSubDlResults(
            results = identityResults,
            title = originalQueryTitle,
            year = originalQueryYear,
            mediaType = requestedType
        )
        val firstCandidate = evaluatedCandidates.firstOrNull()
        val combinedOut = mutableListOf<OnlineSubtitle>()

        // SubDL's top-level `subtitles` array belongs to `results[0]` (when `results` is non-empty).
        // Accept it whenever `results[0]` is an acceptable flexible match (or when `sd_id`/`imdb_id` was targeted).
        val acceptTopLevelSubtitles = sdId != null || !imdbId.isNullOrBlank() ||
            firstCandidate == null || firstCandidate.evaluation.isAcceptableCandidate

        if (acceptTopLevelSubtitles) {
            val data = payload.optJSONArray("subtitles")
            if (data != null) {
                combinedOut += extractSubDlSubtitleList(
                    data = data,
                    fallbackTitle = firstCandidate?.name?.ifBlank { title } ?: title,
                    parentIdentity = firstCandidate
                )
            }
        }

        // Critical: If a weak result came first at results[0], do NOT stop there!
        // Follow up on stronger candidates at results[1..N] using their sd_id or imdb_id.
        if (sdId == null && imdbId.isNullOrBlank() && evaluatedCandidates.size > 1) {
            val firstScore = firstCandidate?.evaluation?.score ?: 0
            val betterFollowUps = evaluatedCandidates
                .drop(1)
                .filter { cand ->
                    cand.evaluation.isAcceptableCandidate &&
                        (cand.sdId != null || !cand.imdbId.isNullOrBlank()) &&
                        (cand.evaluation.score > firstScore + 4 || !(firstCandidate?.evaluation?.isAcceptableCandidate ?: false))
                }
                .sortedByDescending { it.evaluation.score }
                .take(2)

            for (better in betterFollowUps) {
                val followUpSubs = runCatching {
                    searchSubDl(
                        title = better.name.ifBlank { title },
                        language = language,
                        season = season,
                        episode = episode,
                        year = null,
                        apiKey = apiKey,
                        tvSearch = tvSearch,
                        originalQueryTitle = originalQueryTitle,
                        originalQueryYear = originalQueryYear,
                        sdId = better.sdId,
                        imdbId = if (better.sdId == null) better.imdbId else null
                    )
                }.getOrDefault(emptyList())
                combinedOut += followUpSubs
            }
        }

        return combinedOut.distinctBy { it.sourceId }.take(40)
    }

    private fun extractSubDlSubtitleList(
        data: JSONArray,
        fallbackTitle: String,
        parentIdentity: SubDlCandidateIdentity?
    ): List<OnlineSubtitle> = buildList {
        val eval = parentIdentity?.evaluation
        val matchedName = parentIdentity?.name?.takeIf { it.isNotBlank() }
        val candYear = parentIdentity?.year
        for (index in 0 until data.length()) {
            val parent = data.optJSONObject(index) ?: continue
            val unpacked = parent.optJSONArray("unpack_files")
            if (unpacked != null && unpacked.length() > 0) {
                for (fileIndex in 0 until unpacked.length()) {
                    val file = unpacked.optJSONObject(fileIndex) ?: continue
                    val parsed = SubtitleProviderResultParser.subDlSubtitle(
                        url = file.optString("url"),
                        releaseName = file.optString("release_name").ifBlank { file.optString("name") },
                        languageCode = file.optString("language").ifBlank { file.optString("lang") },
                        formatName = file.optString("format"),
                        downloads = file.optInt("downloads"),
                        fallbackTitle = fallbackTitle,
                        providerSeason = file.optInt("season").takeIf { it > 0 } ?: parent.optInt("season").takeIf { it > 0 },
                        providerEpisode = file.optInt("episode").takeIf { it > 0 }
                            ?: file.optInt("episode_from").takeIf { it > 0 }
                            ?: parent.optInt("episode").takeIf { it > 0 }
                            ?: parent.optInt("episode_from").takeIf { it > 0 },
                        providerEpisodeEnd = file.optInt("episode").takeIf { it > 0 }?.let {
                            file.optInt("episode_end").takeIf { it > 0 } ?: it
                        } ?: parent.optInt("episode_end").takeIf { it > 0 },
                        fullSeasonPack = if (file.has("full_season")) file.optBoolean("full_season")
                        else parent.optBoolean("full_season"),
                        matchScore = eval?.score,
                        matchConfidence = eval?.confidence ?: SubtitleMatchConfidence.CONFIRMED,
                        matchedTitle = matchedName,
                        candidateYear = candYear
                    ) ?: continue
                    add(parsed)
                }
            } else {
                val parsed = SubtitleProviderResultParser.subDlSubtitle(
                    url = parent.optString("url"),
                    releaseName = parent.optString("release_name").ifBlank { parent.optString("name") },
                    languageCode = parent.optString("language").ifBlank { parent.optString("lang") },
                    formatName = parent.optString("format"),
                    downloads = parent.optInt("downloads"),
                    fallbackTitle = fallbackTitle,
                    providerSeason = parent.optInt("season").takeIf { it > 0 },
                    providerEpisode = parent.optInt("episode").takeIf { it > 0 } ?: parent.optInt("episode_from").takeIf { it > 0 },
                    providerEpisodeEnd = parent.optInt("episode_end").takeIf { it > 0 },
                    fullSeasonPack = parent.optBoolean("full_season"),
                    matchScore = eval?.score,
                    matchConfidence = eval?.confidence ?: SubtitleMatchConfidence.CONFIRMED,
                    matchedTitle = matchedName,
                    candidateYear = candYear
                ) ?: continue
                add(parsed)
            }
        }
    }

    private suspend fun downloadSubDl(subtitle: OnlineSubtitle): Uri {
        val rawPath = subtitle.sourceId.trim().replace(" ", "%20")
        val downloadUri = when {
            rawPath.startsWith("https://") -> Uri.parse(rawPath)
            rawPath.startsWith("//") -> Uri.parse("https:$rawPath")
            rawPath.startsWith("/") -> Uri.parse("https://dl.subdl.com$rawPath")
            else -> Uri.parse("https://dl.subdl.com/$rawPath")
        }
        require(isTrustedHttpsHost(downloadUri, "subdl.com")) {
            "رابط تنزيل ترجمة SubDL غير آمن"
        }
        val directory = File(app.cacheDir, "online-subtitles").apply { mkdirs() }
        val prefix = "subtitle-subdl-${subtitleCacheToken(subtitle.sourceId)}"
        findReusableCachedSubtitle(directory, prefix)?.let { return Uri.fromFile(it) }

        val downloadRequest = Request.Builder().url(downloadUri.toString())
            .header("User-Agent", AGENT)
            .header("Accept", "*/*")
            .apply {
                val key = loadSlot(SUBDL_KEY_SLOT)?.first
                if (!key.isNullOrBlank()) header("x-api-key", key)
            }.get().build()
        return withDownloadResponse(downloadRequest, "subdl.com") { response ->
            require(isTrustedHttpsUrl(response.request.url.toString(), "subdl.com")) {
                "حوّل SubDL التنزيل إلى نطاق غير موثوق"
            }
            val contentType = response.header("Content-Type")
            val rawBytes = response.body?.byteStream()?.use(::readBounded) ?: byteArrayOf()
            if (!response.isSuccessful) {
                if (isHtmlOrCloudflarePayload(rawBytes, contentType)) {
                    throw SubtitleHttpException(
                        response.code,
                        "تم حجب تنزيل الترجمة من SubDL بواسطة حماية Cloudflare (HTTP ${response.code}). جرّب نتيجة أخرى أو أضف مفتاح SubDL API."
                    )
                }
                throw SubtitleHttpException(
                    response.code,
                    if (response.code in listOf(404, 410)) {
                        "رابط التنزيل غير متاح حالياً أو منتهي الصلاحية"
                    } else {
                        "تعذر تنزيل ترجمة SubDL (HTTP ${response.code})"
                    }
                )
            }
            val bytes = unwrapGzipIfNeeded(rawBytes)
            validateSubtitleDownloadResponse(contentType, bytes, "SubDL")
            val preferArabic = SubtitleQueryCleaner.normalizeLanguage(subtitle.language) == "ar"
            val target = if (bytes.isZip()) {
                extract(
                    bytes = bytes,
                    dir = directory,
                    id = 0L,
                    outputPrefix = prefix,
                    preferredFormat = subtitle.format,
                    preferArabicLegacy = preferArabic,
                    seasonNumber = subtitle.seasonNumber,
                    episodeNumber = subtitle.episodeNumber,
                    expectedTitle = subtitle.matchedTitle ?: subtitle.release
                )
            } else {
                val ext = detect(bytes, preferArabic) ?: run {
                    decodeSubtitleBytes(bytes, preferArabic)
                    throw SubtitlePipelineException(
                        stage = SubtitlePipelineStage.PARSING,
                        code = SubtitleErrorCode.NO_VALID_SUBTITLE_CUES,
                        userMessage = "محتوى ملف الترجمة غير صالح: لا يحتوي على أسطر توقيت صالحة",
                        provider = SUBDL_PROVIDER
                    )
                }
                val normalized = normalizeSubtitleForStorage(bytes, ext, preferArabic)
                if (!hasRenderableSubtitleCues(normalized, ext, preferArabic)) {
                    throw SubtitlePipelineException(
                        stage = SubtitlePipelineStage.PARSING,
                        code = SubtitleErrorCode.NO_VALID_SUBTITLE_CUES,
                        userMessage = "محتوى ملف الترجمة غير صالح: لا يحتوي على أسطر توقيت صالحة",
                        provider = SUBDL_PROVIDER
                    )
                }
                writeSubtitleAtomically(directory, "$prefix.$ext", normalized, preferArabic)
            }
            require(target.length() in 1..MAX_BYTES.toLong()) { "حجم ملف الترجمة غير صالح" }
            Uri.fromFile(target)
        }
    }

    fun search(
        title: String, language: String, season: Int?, episode: Int?,
        mediaUri: Uri? = null, parentImdbId: String? = null
    ): List<OnlineSubtitle> {
        val key = credentials().first
        require(title.isNotBlank()) { "أدخل اسم الفيلم أو المسلسل" }
        val url = Uri.parse("$BASE/subtitles").buildUpon()
            .appendQueryParameter("query", title.trim().take(180).lowercase(Locale.ROOT))
            .appendQueryParameter("languages", language)
            .apply {
                if (mediaUri != null) {
                    runCatching {
                        val hash = OpenSubtitlesMovieHash.calculate(app, mediaUri)
                        val size = if (mediaUri.scheme == "file") File(requireNotNull(mediaUri.path)).length()
                            else app.contentResolver.openFileDescriptor(mediaUri, "r")?.use { it.statSize } ?: -1L
                        if (size > 0L) {
                            appendQueryParameter("moviehash", hash)
                            appendQueryParameter("moviebytesize", size.toString())
                        }
                    }
                }
                if (season != null && episode != null) {
                    appendQueryParameter("type", "episode")
                    appendQueryParameter("season_number", season.toString())
                    appendQueryParameter("episode_number", episode.toString())
                    parentImdbId?.removePrefix("tt")?.toLongOrNull()?.let {
                        appendQueryParameter("parent_imdb_id", it.toString())
                    }
                }
            }.build().toString()
        val req = Request.Builder().url(url).header("Api-Key", key).header("User-Agent", AGENT)
            .header("Accept", "application/json").get().build()
        val data = execute(req).optJSONArray("data") ?: return emptyList()
        return buildList {
            for (i in 0 until data.length()) {
                val a = data.optJSONObject(i)?.optJSONObject("attributes") ?: continue
                val feature = a.optJSONObject("feature_details")
                val providerSeason = feature?.optInt("season_number", -1) ?: -1
                val providerEpisode = feature?.optInt("episode_number", -1) ?: -1
                val providerRelease = a.optString("release", "Subtitle")
                val release = if (providerSeason > 0 && providerEpisode > 0 &&
                    !Regex("""(?i)\bS\d{1,2}E\d{1,3}\b|\b\d{1,2}x\d{1,3}\b""")
                        .containsMatchIn(providerRelease)
                ) {
                    providerRelease + " S%02dE%02d".format(Locale.ROOT, providerSeason, providerEpisode)
                } else providerRelease
                val files = a.optJSONArray("files") ?: continue
                for (j in 0 until files.length()) {
                    val f = files.optJSONObject(j) ?: continue
                    val id = f.optLong("file_id")
                    val ext = f.optString("file_name").substringAfterLast('.', "").lowercase(Locale.ROOT)
                    if (id > 0 && ext in FORMATS) add(
                        OnlineSubtitle(id, a.optString("language"), release,
                            a.optInt("download_count"), ext)
                    )
                }
            }
        }.distinctBy { it.fileId }.take(40)
    }

    private suspend fun downloadOpenSubtitles(fileId: Long, preferArabic: Boolean = false): Uri {
        require(fileId > 0)
        val dir = File(app.cacheDir, "online-subtitles").apply { mkdirs() }
        findReusableCachedSubtitle(dir, "subtitle-$fileId")?.let { return Uri.fromFile(it) }
        val (key, account) = credentials()
        suspend fun downloadLink(token: String): String {
            val body = JSONObject().put("file_id", fileId).toString().toRequestBody(JSON)
            val request = Request.Builder().url("$BASE/download").header("Api-Key", key)
                .header("Authorization", "Bearer $token").header("User-Agent", AGENT)
                .post(body).build()
            return executeDownloadApi(request).optString("link")
                .takeIf { it.isNotBlank() } ?: error("لم توفر OpenSubtitles رابط تنزيل للترجمة")
        }
        val link = try {
            downloadLink(openSubtitlesToken(key, account))
        } catch (expired: SubtitleHttpException) {
            if (expired.statusCode != 401 && expired.statusCode != 403) throw expired
            cachedOpenSubtitlesToken = null
            downloadLink(openSubtitlesToken(key, account, forceRefresh = true))
        }
        val linkUri = Uri.parse(link)
        require(linkUri.scheme == "https" && !linkUri.host.isNullOrBlank() &&
            linkUri.userInfo == null && linkUri.port in listOf(-1, 443)
        ) { "رابط الترجمة غير آمن" }
        return withDownloadResponse(Request.Builder().url(linkUri.toString()).get().build()) { response ->
            if (response.request.url.isHttps.not() || response.request.url.username.isNotEmpty() ||
                response.request.url.password.isNotEmpty()
            ) error("حوّل OpenSubtitles التنزيل إلى رابط غير آمن")
            if (!response.isSuccessful) error("تعذر تنزيل الترجمة (HTTP ${response.code})")
            val rawBytes = response.body?.byteStream()?.use(::readBounded) ?: error("ملف الترجمة فارغ")
            val bytes = unwrapGzipIfNeeded(rawBytes)
            require(bytes.isNotEmpty() && bytes.size <= MAX_BYTES) { "حجم ملف الترجمة غير صالح" }
            val target = if (bytes.isZip()) extract(bytes, dir, fileId, preferArabicLegacy = preferArabic) else {
                val ext = detect(bytes, preferArabic) ?: run {
                    decodeSubtitleBytes(bytes, preferArabic)
                    throw SubtitlePipelineException(
                        stage = SubtitlePipelineStage.PARSING,
                        code = SubtitleErrorCode.NO_VALID_SUBTITLE_CUES,
                        userMessage = "الملف لا يحتوي على مقاطع ترجمة صالحة",
                        provider = "opensubtitles"
                    )
                }
                val normalized = normalizeSubtitleForStorage(bytes, ext, preferArabic)
                if (!hasRenderableSubtitleCues(normalized, ext, preferArabic)) {
                    throw SubtitlePipelineException(
                        stage = SubtitlePipelineStage.PARSING,
                        code = SubtitleErrorCode.NO_VALID_SUBTITLE_CUES,
                        userMessage = "الملف لا يحتوي على مقاطع ترجمة صالحة",
                        provider = "opensubtitles"
                    )
                }
                writeSubtitleAtomically(dir, "subtitle-$fileId.$ext", normalized, preferArabic)
            }
            require(target.length() in 1..MAX_BYTES.toLong())
            Uri.fromFile(target)
        }
    }

    internal fun extract(
        bytes: ByteArray,
        dir: File,
        id: Long,
        outputPrefix: String = "subtitle-$id",
        preferredFormat: String? = null,
        preferArabicLegacy: Boolean = false,
        seasonNumber: Int? = null,
        episodeNumber: Int? = null,
        expectedTitle: String? = null
    ): File {
        var bestCandidate: Triple<String, ByteArray, Int>? = null
        var sawSupportedExtensionEntry = false
        var sawEpisodeConflictEntry = false
        val cleanedExpectedTitle = expectedTitle
            ?.let { SubtitleQueryCleaner.clean(it).title.ifBlank { it } }
            ?.takeIf { it.isNotBlank() }

        fun evaluateZipCandidate(entryName: String, rawEntryBytes: ByteArray) {
            if (isUnsafeZipEntryPath(entryName)) return
            val baseName = entryName.replace('\\', '/').substringAfterLast('/').trim()
            if (baseName.isEmpty() ||
                entryName.startsWith("__MACOSX/", ignoreCase = true) ||
                baseName.startsWith("._")
            ) return

            val entryExt = baseName.substringAfterLast('.', "").lowercase(Locale.ROOT)
            val knownCandidate = entryExt in FORMATS ||
                entryExt == "txt" ||
                entryExt == "sub" ||
                entryExt == "sbv" ||
                baseName == entryExt
            val nonSubtitleAsset = entryExt in NON_SUBTITLE_EXTENSIONS
            if (!knownCandidate && (nonSubtitleAsset || bestCandidate != null)) return

            val rawPayload = runCatching { unwrapGzipIfNeeded(rawEntryBytes) }.getOrNull() ?: return
            if (rawPayload.isEmpty()) return

            val detectedExt = detect(rawPayload, preferArabicLegacy)
                ?: entryExt.takeIf { it in FORMATS }
                ?: return
            if (detectedExt !in FORMATS) return
            sawSupportedExtensionEntry = true

            val normalizedPayload = runCatching {
                normalizeSubtitleForStorage(rawPayload, detectedExt, preferArabicLegacy)
            }.getOrNull() ?: return

            if (!isValidSubtitlePayload(normalizedPayload, detectedExt, preferArabicLegacy)) return
            if (!hasRenderableSubtitleCues(normalizedPayload, detectedExt, preferArabicLegacy)) return

            var score = 0
            val normalizedPath = entryName.replace('\\', '/')
            if (seasonNumber != null || episodeNumber != null) {
                val parsedEp = SubtitleResultPolicy.parseReleaseEpisode(normalizedPath)
                val isMultiRange = SubtitleResultPolicy.isMultiEpisodeRange(normalizedPath, seasonNumber)
                val explicitConflict = !isMultiRange && (
                    (seasonNumber != null && parsedEp?.first != null && parsedEp.first != seasonNumber) ||
                        (episodeNumber != null && parsedEp?.second != null && parsedEp.second != episodeNumber)
                    )
                if (explicitConflict) {
                    sawEpisodeConflictEntry = true
                    return
                }
                when {
                    isMultiRange -> score -= 120
                    seasonNumber != null && episodeNumber != null &&
                        parsedEp?.first == seasonNumber && parsedEp.second == episodeNumber ->
                        score += 140
                    episodeNumber != null && parsedEp?.second == episodeNumber &&
                        (seasonNumber == null || parsedEp.first == null || parsedEp.first == seasonNumber) ->
                        score += 95
                }
            }

            if (cleanedExpectedTitle != null) {
                val entryCleanTitle = SubtitleQueryCleaner.clean(baseName).title
                if (entryCleanTitle.isNotBlank()) {
                    val titleEval = SubtitleTitleMatcher.evaluate(cleanedExpectedTitle, entryCleanTitle)
                    if (titleEval.isExactOrStrongMatch) score += 25
                    else if (titleEval.isAcceptableCandidate) score += 10
                }
            }

            val decodedSample = runCatching {
                String(normalizedPayload, 0, minOf(normalizedPayload.size, 8192), Charsets.UTF_8)
            }.getOrDefault("")
            val arabicCharCount = decodedSample.count { it in '\u0600'..'\u06FF' }
            val lowerName = normalizedPath.lowercase(Locale.ROOT)
            val looksArabicName = Regex("""(?:^|[._\-\s/])(?:ar|ara|arabic)(?:[._\-\s/]|$)|عرب""").containsMatchIn(lowerName)
            val looksEnglishName = Regex("""(?:^|[._\-\s/])(?:en|eng|english)(?:[._\-\s/]|$)""").containsMatchIn(lowerName)
            if (preferArabicLegacy) {
                if (looksArabicName || arabicCharCount >= 8) score += 55
                else if (looksEnglishName) score -= 25
            } else {
                if (looksEnglishName || (arabicCharCount == 0 && !looksArabicName)) score += 35
                else if (looksArabicName || arabicCharCount >= 8) score -= 25
            }
            if (preferredFormat != null && detectedExt.equals(preferredFormat, ignoreCase = true)) {
                score += 20
            } else if (detectedExt == "srt") {
                score += 10
            }

            val currentBest = bestCandidate
            if (currentBest == null ||
                score > currentBest.third ||
                (score == currentBest.third && normalizedPayload.size > currentBest.second.size)
            ) {
                bestCandidate = Triple(detectedExt, normalizedPayload, score)
            }
        }

        val charsetsToTry: List<Charset?> = buildList {
            add(null) // UTF-8 default
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.N) {
                runCatching { Charset.forName("windows-1256") }.getOrNull()?.let(::add)
                add(Charsets.ISO_8859_1)
            }
        }

        var lastArchiveError: Throwable? = null
        var needCentralDirFallback = false

        for (entryCharset in charsetsToTry) {
            val zipStream = try {
                if (entryCharset != null && Build.VERSION.SDK_INT >= Build.VERSION_CODES.N) {
                    ZipInputStream(bytes.inputStream(), entryCharset)
                } else {
                    ZipInputStream(bytes.inputStream())
                }
            } catch (t: Throwable) {
                lastArchiveError = t
                continue
            }
            val attemptResult = runCatching {
                zipStream.use { zip ->
                    while (true) {
                        val entry = try {
                            zip.nextEntry
                        } catch (entryHeaderErr: Exception) {
                            if (entryHeaderErr is IllegalArgumentException) throw entryHeaderErr
                            needCentralDirFallback = true
                            lastArchiveError = entryHeaderErr
                            break
                        } ?: break

                        val entryName = entry.name.orEmpty()
                        if (!entry.isDirectory && !isUnsafeZipEntryPath(entryName)) {
                            // Isolate per-entry read/decompression failures so a corrupt entry
                            // never prevents reading subsequent valid subtitle files in the ZIP!
                            val entryRead = runCatching {
                                val output = ByteArrayOutputStream()
                                val buffer = ByteArray(8192)
                                var total = 0
                                while (true) {
                                    val n = readStreamWithProgress(zip, buffer)
                                    if (n < 0) break
                                    total += n
                                    if (total > MAX_BYTES) {
                                        throw SubtitlePipelineException(
                                            stage = SubtitlePipelineStage.VALIDATION,
                                            code = SubtitleErrorCode.FILE_TOO_LARGE,
                                            userMessage = "حجم ملف الترجمة يتجاوز الحد المسموح"
                                        )
                                    }
                                    output.write(buffer, 0, n)
                                }
                                output.toByteArray()
                            }
                            entryRead.onSuccess { rawEntryBytes ->
                                evaluateZipCandidate(entryName, rawEntryBytes)
                            }.onFailure { entryErr ->
                                needCentralDirFallback = true
                                lastArchiveError = entryErr
                            }
                        }
                        runCatching { zip.closeEntry() }
                    }
                }
            }
            if (attemptResult.isSuccess) {
                if (!needCentralDirFallback) lastArchiveError = null
                break
            }
            val err = attemptResult.exceptionOrNull()
            lastArchiveError = err
            if (err !is IllegalArgumentException) {
                needCentralDirFallback = true
                break
            }
        }

        // Central-directory ZipFile fallback: recovers valid entries even when an earlier entry
        // in the archive had a corrupted deflate stream that halted sequential ZipInputStream!
        if ((needCentralDirFallback || bestCandidate == null) && bytes.isZip()) {
            extractViaCentralDirectory(dir, bytes, charsetsToTry, ::evaluateZipCandidate)
        }

        val chosen = bestCandidate
        if (chosen != null) {
            return writeSubtitleAtomically(
                dir,
                "$outputPrefix.${chosen.first}",
                chosen.second,
                preferArabicLegacy
            )
        }
        if (sawEpisodeConflictEntry) {
            throw SubtitlePipelineException(
                stage = SubtitlePipelineStage.ARCHIVE,
                code = SubtitleErrorCode.ARCHIVE_EMPTY_OR_CORRUPT,
                userMessage = "الأرشيف لا يحتوي على ترجمة مطابقة للحلقة المطلوبة"
            )
        }
        if (sawSupportedExtensionEntry) {
            throw SubtitlePipelineException(
                stage = SubtitlePipelineStage.PARSING,
                code = SubtitleErrorCode.NO_VALID_SUBTITLE_CUES,
                userMessage = "محتوى ملف الترجمة غير صالح: لا يحتوي على أسطر توقيت صالحة"
            )
        }
        if (lastArchiveError != null) {
            throw SubtitlePipelineException(
                stage = SubtitlePipelineStage.ARCHIVE,
                code = SubtitleErrorCode.ARCHIVE_EMPTY_OR_CORRUPT,
                userMessage = "الأرشيف لا يحتوي على ملف ترجمة مدعوم أو أنه تالف",
                cause = lastArchiveError
            )
        }
        throw SubtitlePipelineException(
            stage = SubtitlePipelineStage.ARCHIVE,
            code = SubtitleErrorCode.ARCHIVE_EMPTY_OR_CORRUPT,
            userMessage = "الأرشيف لا يحتوي على ملف ترجمة مدعوم"
        )
    }

    private fun extractViaCentralDirectory(
        dir: File,
        bytes: ByteArray,
        charsetsToTry: List<Charset?>,
        onEntry: (String, ByteArray) -> Unit
    ) {
        dir.mkdirs()
        val tempZip = runCatching { File.createTempFile("archive-", ".zip.part", dir) }.getOrNull() ?: return
        try {
            tempZip.writeBytes(bytes)
            for (charset in charsetsToTry) {
                val opened = runCatching {
                    val zipFile = if (charset != null && Build.VERSION.SDK_INT >= Build.VERSION_CODES.N) {
                        java.util.zip.ZipFile(tempZip, charset)
                    } else {
                        java.util.zip.ZipFile(tempZip)
                    }
                    zipFile.use { zf ->
                        val entries = zf.entries()
                        while (entries.hasMoreElements()) {
                            val entry = runCatching { entries.nextElement() }.getOrNull() ?: continue
                            val name = entry.name.orEmpty()
                            if (entry.isDirectory || isUnsafeZipEntryPath(name)) continue
                            if (entry.size > MAX_BYTES) continue
                            val data = runCatching {
                                zf.getInputStream(entry).use(::readBounded)
                            }.getOrNull() ?: continue
                            onEntry(name, data)
                        }
                    }
                }
                if (opened.isSuccess) break
            }
        } finally {
            runCatching { tempZip.delete() }
        }
    }

    private fun isUnsafeZipEntryPath(rawName: String): Boolean {
        if (rawName.isBlank() || rawName.contains('\u0000')) return true
        val normalized = rawName.replace('\\', '/')
        if (normalized.startsWith("/") || Regex("^[A-Za-z]:").containsMatchIn(normalized)) return true
        val segments = normalized.split('/')
        return segments.any { it == ".." }
    }


    /**
     * Manually follows bounded HTTPS redirects using cancellable enqueue so cancelling
     * the coroutine immediately aborts in-flight network I/O without internal coroutine APIs.
     */
    private suspend fun <T> withDownloadResponse(
        request: Request,
        allowedDomain: String? = null,
        consume: (okhttp3.Response) -> T
    ): T {
        var current = request
        repeat(MAX_DOWNLOAD_REDIRECTS + 1) { hop ->
            val response = suspendCancellableCoroutine<okhttp3.Response> { cont ->
                val call = downloadClient.newCall(current)
                cont.invokeOnCancellation { call.cancel() }
                call.enqueue(object : Callback {
                    override fun onFailure(call: Call, e: IOException) {
                        if (cont.isActive) cont.resumeWithException(e)
                    }

                    override fun onResponse(call: Call, response: okhttp3.Response) {
                        if (cont.isActive) {
                            cont.resume(response)
                        } else {
                            response.close()
                        }
                    }
                })
            }

            if (response.code !in 300..399) {
                return response.use { res ->
                    consume(res)
                }
            }

            val location = response.header("Location")
            val nextUrl = location?.let { current.url.resolve(it) }
            response.close()
            require(nextUrl != null) { "أعاد مزود الترجمة تحويلاً دون وجهة صالحة" }
            require(current.method == "GET") {
                "رُفض تحويل طلب POST حفاظاً على سلامة بيانات الدخول"
            }
            require(isSafeSubtitleDownloadUrl(nextUrl.toString(), allowedDomain)) {
                if (allowedDomain == null) "رابط إعادة التوجيه ليس HTTPS آمناً"
                else "حوّل مزود الترجمة التنزيل إلى نطاق غير موثوق"
            }
            require(hop < MAX_DOWNLOAD_REDIRECTS) {
                "تجاوز مزود الترجمة الحد المسموح لإعادة التوجيه"
            }
            val builder = current.newBuilder().url(nextUrl).get()
            if (!nextUrl.host.equals(current.url.host, ignoreCase = true)) {
                builder.removeHeader("Authorization")
                    .removeHeader("Api-Key")
                    .removeHeader("x-api-key")
            }
            current = builder.build()
        }
        throw IOException("تعذر إكمال إعادة توجيه تنزيل الترجمة")
    }

    private fun openSubtitlesToken(
        apiKey: String,
        account: Pair<String, String>,
        forceRefresh: Boolean = false
    ): String {
        val now = System.currentTimeMillis()
        if (!forceRefresh) {
            cachedOpenSubtitlesToken?.takeIf { it.expiresAtMs > now + TOKEN_REFRESH_SKEW_MS }
                ?.let { return it.value }
        }
        synchronized(tokenLock) {
            val checkedAt = System.currentTimeMillis()
            if (!forceRefresh) {
                cachedOpenSubtitlesToken
                    ?.takeIf { it.expiresAtMs > checkedAt + TOKEN_REFRESH_SKEW_MS }
                    ?.let { return it.value }
            }
            val body = JSONObject().put("username", account.first).put("password", account.second)
                .toString().toRequestBody(JSON)
            val request = Request.Builder().url("$BASE/login").header("Api-Key", apiKey)
                .header("User-Agent", AGENT).post(body).build()
            val response = execute(request)
            val token = response.optString("token").takeIf { it.isNotBlank() }
                ?: error("تعذر تسجيل الدخول إلى OpenSubtitles")
            val ttlSeconds = response.optLong("expires_in", DEFAULT_TOKEN_TTL_SECONDS)
                .coerceIn(60L, MAX_TOKEN_TTL_SECONDS)
            cachedOpenSubtitlesToken = CachedOpenSubtitlesToken(
                token,
                checkedAt + ttlSeconds * 1_000L
            )
            return token
        }
    }

    private fun isTrustedHttpsHost(uri: Uri, baseDomain: String): Boolean =
        isSafeSubtitleDownloadUrl(uri.toString(), baseDomain)

    private fun isTrustedHttpsUrl(url: String, baseDomain: String): Boolean =
        runCatching { isTrustedHttpsHost(Uri.parse(url), baseDomain) }.getOrDefault(false)

    private fun credentials(): Pair<String, Pair<String, String>> {
        val key = loadSlot(KEY_SLOT)?.first ?: error("أدخل مفتاح API في نافذة البحث")
        val account = loadSlot(USER_SLOT) ?: error("أدخل حساب OpenSubtitles")
        require(key.isNotBlank() && account.first.isNotBlank() && account.second.isNotBlank())
        return key to account
    }

    /** Cancellable JSON request used by the download flow, including its API-key headers. */
    private suspend fun executeDownloadApi(request: Request): JSONObject =
        withDownloadResponse(request, request.url.host) { response ->
            val contentType = response.header("Content-Type")
            val rawBytes = response.body?.byteStream()?.use(::readBounded) ?: byteArrayOf()
            val body = runCatching { String(rawBytes, Charsets.UTF_8) }.getOrDefault("")
            if (!response.isSuccessful) {
                if (response.code == 429) {
                    if (request.url.host == PUBLIC_HOST) {
                        throw SubtitleHttpException(
                            429,
                            "تم بلوغ الحد اليومي للبحث المجاني في subtitles.website. أضف مفتاح API مجانيًا من الإعدادات الاختيارية في نافذة البحث."
                        )
                    }
                    throw SubtitleHttpException(
                        429,
                        "أوقف مزود الترجمة الطلبات مؤقتًا (HTTP 429). انتظر قليلًا ثم أعد المحاولة."
                    )
                }
                if (response.code == 401 || response.code == 403) {
                    throw SubtitleHttpException(
                        response.code,
                        "مفتاح خدمة الترجمة غير صالح أو انتهت صلاحية جلسة الدخول."
                    )
                }
                if (isHtmlOrCloudflarePayload(rawBytes, contentType)) {
                    throw SubtitleHttpException(
                        response.code,
                        "تعذر الوصول إلى مزود الترجمة بسبب حماية Cloudflare أو صفحة ويب مؤقتة (HTTP ${response.code})."
                    )
                }
                val message = runCatching { JSONObject(body).optString("message") }
                    .getOrNull()?.takeIf(String::isNotBlank)
                throw SubtitleHttpException(
                    response.code,
                    message ?: "خدمة الترجمة أعادت خطأ (HTTP ${response.code})"
                )
            }
            if (isHtmlOrCloudflarePayload(rawBytes, contentType)) {
                error("تعذر إتمام تنزيل الترجمة بسبب حماية Cloudflare أو استجابة HTML غير متوقعة.")
            }
            runCatching { JSONObject(body) }.getOrElse {
                error("أعاد مزود الترجمة استجابة غير مفهومة أثناء تجهيز رابط التنزيل.")
            }
        }

    private fun execute(request: Request): JSONObject {
        val response = client.newCall(request).execute()
        response.use {
            val contentType = it.header("Content-Type")
            val rawBytes = it.body?.byteStream()?.use(::readBounded) ?: byteArrayOf()
            val text = runCatching { String(rawBytes, Charsets.UTF_8) }.getOrDefault("")
            if (!it.isSuccessful) {
                if (it.code == 429) {
                    if (request.url.host == PUBLIC_HOST) {
                        throw SubtitleHttpException(
                            429,
                            "تم بلوغ الحد اليومي للبحث المجاني في subtitles.website. أضف مفتاح API مجانيًا من الإعدادات الاختيارية في نافذة البحث."
                        )
                    } else {
                        error("أوقف مزود الترجمة الطلبات مؤقتًا (HTTP 429). انتظر قليلًا ثم أعد المحاولة.")
                    }
                }
                if (it.code == 401 || it.code == 403) {
                    throw SubtitleHttpException(it.code, "مفتاح خدمة الترجمة غير صالح أو انتهت صلاحية جلسة الدخول.")
                }
                if (isHtmlOrCloudflarePayload(rawBytes, contentType)) {
                    throw SubtitleHttpException(
                        it.code,
                        "تعذر البحث في مزود الترجمة بسبب حماية Cloudflare أو صفحة HTML مؤقتة (HTTP ${it.code})."
                    )
                }
                val message = runCatching { JSONObject(text).optString("message") }.getOrNull()
                throw SubtitleHttpException(
                    it.code,
                    message?.takeIf(String::isNotBlank) ?: "خدمة الترجمة أعادت خطأ (HTTP " + it.code + ")"
                )
            }
            if (isHtmlOrCloudflarePayload(rawBytes, contentType)) {
                error("تعذر البحث لأن مزود الترجمة أعاد صفحة HTML أو حماية Cloudflare بدلاً من النتائج.")
            }
            return runCatching { JSONObject(text) }.getOrElse {
                error("أعاد مزود الترجمة استجابة بحث غير صالحة.")
            }
        }
    }

    /** Enforce the limit while streaming; never buffer an untrusted response of arbitrary size. */
    private fun readBounded(input: InputStream): ByteArray {
        val output = ByteArrayOutputStream()
        val buffer = ByteArray(8192)
        var total = 0
        while (true) {
            // Content providers and wrapped streams should make progress for a
            // positive-length read, but tolerate OEM/provider implementations
            // that transiently return zero instead of spinning forever.
            val count = readStreamWithProgress(input, buffer)
            if (count < 0) break
            total += count
            require(total <= MAX_BYTES) { "حجم ملف الترجمة يتجاوز الحد المسموح" }
            output.write(buffer, 0, count)
        }
        return output.toByteArray()
    }

    private fun findReusableCachedSubtitle(dir: File, prefix: String): File? {
        val candidates = dir.listFiles()?.filter { it.name.startsWith("$prefix.") }.orEmpty()
        var valid: File? = null
        for (file in candidates) {
            if (valid == null && isValidCachedSubtitle(file)) {
                valid = file
            } else if (file.isFile) {
                runCatching { file.delete() }
            }
        }
        return valid
    }

    private fun isValidCachedSubtitle(file: File): Boolean {
        if (!file.isFile || file.length() !in 1..MAX_BYTES.toLong()) return false
        val ext = file.extension.lowercase(Locale.ROOT)
        if (ext !in FORMATS) return false
        val bytes = runCatching { file.readBytes() }.getOrNull() ?: return false
        if (!isValidSubtitlePayload(bytes, ext)) return false
        // Reject legacy non-UTF-8 cached files (e.g. UTF-16 or Windows-1256) so they are
        // re-saved cleanly as UTF-8 for Media3 playback compatibility.
        return runCatching {
            val offset = if (bytes.size >= 3 &&
                bytes[0] == 0xEF.toByte() && bytes[1] == 0xBB.toByte() && bytes[2] == 0xBF.toByte()
            ) 3 else 0
            Charsets.UTF_8.newDecoder()
                .onMalformedInput(java.nio.charset.CodingErrorAction.REPORT)
                .onUnmappableCharacter(java.nio.charset.CodingErrorAction.REPORT)
                .decode(java.nio.ByteBuffer.wrap(bytes, offset, bytes.size - offset))
            true
        }.getOrDefault(false)
    }

    private fun writeSubtitleAtomically(
        dir: File,
        fileName: String,
        bytes: ByteArray,
        preferArabicLegacy: Boolean = false
    ): File {
        require(bytes.size in 1..MAX_BYTES) { "حجم ملف الترجمة غير صالح" }
        val safeName = fileName.replace('\\', '/').substringAfterLast('/').trim()
        require(safeName.isNotBlank() && safeName == fileName && !safeName.contains("..")) {
            "اسم ملف الترجمة غير صالح"
        }
        val ext = safeName.substringAfterLast('.', "").lowercase(Locale.ROOT)
        require(isValidSubtitlePayload(bytes, ext, preferArabicLegacy)) { "محتوى ملف الترجمة غير صالح" }
        dir.mkdirs()
        val canonicalDir = dir.canonicalFile
        val target = File(canonicalDir, safeName).canonicalFile
        require(target.parentFile == canonicalDir) { "مسار ملف الترجمة غير آمن" }
        val temporary = File.createTempFile("subtitle-", ".part", canonicalDir)
        try {
            writeFileAtomically(
                temporary,
                target,
                bytes,
                "تعذر اعتماد ملف الترجمة بعد التنزيل دون فقدان النسخة السابقة."
            )
            return target
        } finally {
            if (temporary.exists()) temporary.delete()
        }
    }

    private fun ByteArray.isZip() = size > 3 && this[0] == 0x50.toByte() && this[1] == 0x4b.toByte()

    private fun unwrapGzipIfNeeded(bytes: ByteArray): ByteArray {
        val isGzip = bytes.size > 3 &&
            bytes[0] == 0x1f.toByte() &&
            bytes[1] == 0x8b.toByte() &&
            bytes[2] == 0x08.toByte()
        if (!isGzip) return bytes
        return try {
            GZIPInputStream(bytes.inputStream()).use(::readBounded)
        } catch (pipelineError: SubtitlePipelineException) {
            throw pipelineError
        } catch (sizeError: IllegalArgumentException) {
            throw sizeError
        } catch (gzipError: Exception) {
            throw SubtitlePipelineException(
                stage = SubtitlePipelineStage.ARCHIVE,
                code = SubtitleErrorCode.ARCHIVE_EMPTY_OR_CORRUPT,
                userMessage = "ملف الترجمة المضغوط تالف أو غير مكتمل",
                cause = gzipError
            )
        }
    }

    private fun detect(bytes: ByteArray, preferArabicLegacy: Boolean = false): String? =
        detectSubtitleFormat(bytes, preferArabicLegacy)

    private companion object {
        fun defaultHttpClient(): OkHttpClient = OkHttpClient.Builder()
            // Provider API calls carry API keys/tokens; never follow redirects that
            // could forward custom credential headers to another origin.
            .followRedirects(false)
            .followSslRedirects(false)
            .connectTimeout(15, TimeUnit.SECONDS)
            .readTimeout(30, TimeUnit.SECONDS)
            .callTimeout(45, TimeUnit.SECONDS)
            .build()

        const val BASE = "https://api.opensubtitles.com/api/v1"
        const val PUBLIC_HOST = "subtitles.website"
        const val PUBLIC_BASE = "https://subtitles.website/strapi"
        const val PUBLIC_API = "$PUBLIC_BASE/api"
        const val PUBLIC_PROVIDER = "subtitleSearchEngine"
        const val WEBSITE_KEY_SLOT = "subtitles_website_api_key"
        const val SUBDL_KEY_SLOT = "subdl_api_key"
        const val SUBDL_API = "https://api.subdl.com/api/v1/subtitles"
        const val SUBDL_V2_FILES_API = "https://api.subdl.com/api/v2/files/search"
        const val SUBDL_V2_MOVIES_API = "https://api.subdl.com/api/v2/movies/search"
        const val SUBDL_PROVIDER = "subdl"
        const val SUBF2M_PROVIDER = "subf2m"
        const val AGENT = "MalekPlayer v2.0.0"
        const val KEY_SLOT = "opensubtitles_api_key"
        const val USER_SLOT = "opensubtitles_account"
        const val MAX_BYTES = 8 * 1024 * 1024
        const val DEFAULT_TOKEN_TTL_SECONDS = 900L
        const val MAX_TOKEN_TTL_SECONDS = 3_600L
        const val TOKEN_REFRESH_SKEW_MS = 30_000L
        const val MAX_DOWNLOAD_REDIRECTS = 5
        val JSON = "application/json; charset=utf-8".toMediaType()
        val FORMATS = setOf("srt", "ass", "ssa", "vtt")
        val NON_SUBTITLE_EXTENSIONS = setOf(
            "jpg", "jpeg", "png", "gif", "webp", "bmp", "ico", "svg",
            "nfo", "url", "lnk", "exe", "dll", "bat", "sh", "zip", "rar", "7z",
            "pdf", "html", "htm", "css", "js", "json", "xml", "ds_store"
        )
    }
}
