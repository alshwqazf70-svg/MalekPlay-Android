package com.malekplay.translation

import java.nio.ByteBuffer
import java.nio.charset.CharacterCodingException
import java.nio.charset.Charset
import java.nio.charset.CodingErrorAction
import java.nio.charset.MalformedInputException
import java.nio.charset.StandardCharsets

/** Small, deterministic SRT/VTT/ASS/SSA parser helpers kept independent from ML Kit for unit testing. */
internal object SrtSubtitleParser {
    private val timingPattern = Regex(
        """^\s*(?:\d{1,3}:)?\d{1,2}:\d{1,2}(?:[,.]\d{1,4}|:\d{1,2})?\s*-->\s*(?:\d{1,3}:)?\d{1,2}:\d{1,2}(?:[,.]\d{1,4}|:\d{1,2})?(?:\s+.*)?\s*$"""
    )
    private val timingEndpointPattern = Regex(
        """^(?:(\d{1,3}):)?(\d{1,2}):(\d{1,2})(?:([,.])(\d{1,4})|:(\d{1,2}))?$"""
    )
    private val invisibleDirectionMarks = Regex("""[\u0000\u200B-\u200F\u202A-\u202E\u2066-\u2069\u061C\uFEFF\u00A0]""")
    private val illegalControlChars = Regex("""[\u0000-\u0008\u000B\u000C\u000E-\u001F\u007F]""")
    private val vttTimestampPattern = Regex("""((?:\d{1,3}:)?\d{1,2}:\d{1,2})\.(\d{1,4})""")
    private val markupPattern = Regex("""<[^>]+>""")
    private val assOverridePattern = Regex("""\{\\[^}]*\}""")
    private val protectedMarkupPattern = Regex("""<[^>]+>|\{\\[^}]*\}|\\[NnHh]""")
    private val assTimestampPattern = Regex("""^(\d+):(\d{2}):(\d{2})[.,](\d{1,3})$""")

    data class ParsedTimingRange(
        val startMs: Long,
        val endMs: Long,
        val settingsSuffix: String = ""
    )

    internal data class Utf8Inspection(
        val validMultiByteCount: Int,
        val invalidInteriorCount: Int,
        val truncatedAtEnd: Boolean,
        val trailingIncompleteBytes: Int
    )

    fun cleanTimingLine(line: String): String =
        invisibleDirectionMarks.replace(line, " ").map { char ->
            when (char) {
                in '\u0660'..'\u0669' -> ('0'.code + char.code - '\u0660'.code).toChar()
                in '\u06F0'..'\u06F9' -> ('0'.code + char.code - '\u06F0'.code).toChar()
                '٫' -> '.'
                '٬' -> ','
                else -> char
            }
        }.joinToString("").replace(Regex("""\s+"""), " ").trim()

    fun isTimingLine(line: String): Boolean =
        line.contains("-->") && parseTimingLine(line) != null

    fun parseTimingLine(line: String): ParsedTimingRange? {
        val cleaned = cleanTimingLine(line)
        if (!timingPattern.matches(cleaned)) return null
        val arrowIdx = cleaned.indexOf("-->")
        if (arrowIdx <= 0) return null
        val leftPart = cleaned.substring(0, arrowIdx).trim()
        val rightRemainder = cleaned.substring(arrowIdx + 3).trim()
        if (leftPart.isEmpty() || rightRemainder.isEmpty()) return null

        val rightTokens = rightRemainder.split(' ').filter { it.isNotBlank() }
        val rightTimeToken = rightTokens.firstOrNull() ?: return null
        val startMs = parseTimingEndpointMs(leftPart) ?: return null
        val endMs = parseTimingEndpointMs(rightTimeToken) ?: return null
        if (endMs < startMs) return null

        val suffix = if (rightTokens.size > 1) {
            rightTokens.subList(1, rightTokens.size).joinToString(" ")
        } else {
            ""
        }
        return ParsedTimingRange(startMs = startMs, endMs = endMs, settingsSuffix = suffix)
    }

    fun canonicalizeTimingLine(line: String, format: String): String {
        val parsed = parseTimingLine(line) ?: return cleanTimingLine(line)
        val useDot = format.equals("vtt", ignoreCase = true)
        val sep = if (useDot) '.' else ','
        val start = formatMillisTimestamp(parsed.startMs, sep)
        val end = formatMillisTimestamp(parsed.endMs, sep)
        return if (useDot && parsed.settingsSuffix.isNotBlank()) {
            "$start --> $end ${parsed.settingsSuffix}"
        } else {
            "$start --> $end"
        }
    }

    private fun parseTimingEndpointMs(token: String): Long? {
        val match = timingEndpointPattern.matchEntire(token.trim()) ?: return null
        val hoursGroup = match.groupValues[1]
        val minutes = match.groupValues[2].toLongOrNull() ?: return null
        val seconds = match.groupValues[3].toLongOrNull() ?: return null
        val hours = if (hoursGroup.isNotEmpty()) hoursGroup.toLongOrNull() ?: return null else 0L
        if (hours < 0L || minutes !in 0L..59L || seconds !in 0L..59L) return null

        val millisDigits = match.groupValues[5]
        val colonFramesDigits = match.groupValues[6]
        val millis = when {
            millisDigits.isNotEmpty() -> {
                val padded = millisDigits.padEnd(3, '0').take(3)
                padded.toLongOrNull() ?: return null
            }
            colonFramesDigits.isNotEmpty() -> {
                val frames = colonFramesDigits.toLongOrNull() ?: return null
                if (frames !in 0L..99L) return null
                (frames * 10L).coerceAtMost(999L)
            }
            else -> 0L
        }
        return hours * 3_600_000L + minutes * 60_000L + seconds * 1_000L + millis
    }

    private fun formatMillisTimestamp(totalMs: Long, decimalSeparator: Char): String {
        val safeMs = totalMs.coerceAtLeast(0L)
        val hours = safeMs / 3_600_000L
        val minutes = (safeMs / 60_000L) % 60L
        val seconds = (safeMs / 1_000L) % 60L
        val millis = safeMs % 1_000L
        return if (hours >= 100L) {
            "%d:%02d:%02d%c%03d".format(java.util.Locale.ROOT, hours, minutes, seconds, decimalSeparator, millis)
        } else {
            "%02d:%02d:%02d%c%03d".format(java.util.Locale.ROOT, hours, minutes, seconds, decimalSeparator, millis)
        }
    }

    fun hasTimingLine(text: String): Boolean =
        text.lineSequence().any(::isTimingLine)

    fun sanitizeControlCharacters(text: String): String =
        if (text.isEmpty()) text else illegalControlChars.replace(text, "")

    fun decode(bytes: ByteArray): String {
        require(bytes.isNotEmpty()) { "ملف الترجمة فارغ" }
        val raw = when {
            bytes.startsWith(byteArrayOf(0xFF.toByte(), 0xFE.toByte(), 0x00.toByte(), 0x00.toByte())) ->
                decodeStrict(bytes, 4, Charset.forName("UTF-32LE"), unitSize = 4)
            bytes.startsWith(byteArrayOf(0x00.toByte(), 0x00.toByte(), 0xFE.toByte(), 0xFF.toByte())) ->
                decodeStrict(bytes, 4, Charset.forName("UTF-32BE"), unitSize = 4)
            bytes.startsWith(byteArrayOf(0xEF.toByte(), 0xBB.toByte(), 0xBF.toByte())) ->
                decodeStrict(bytes, 3, StandardCharsets.UTF_8, unitSize = 1)
            bytes.startsWith(byteArrayOf(0xFF.toByte(), 0xFE.toByte())) ->
                decodeStrict(bytes, 2, StandardCharsets.UTF_16LE, unitSize = 2)
            bytes.startsWith(byteArrayOf(0xFE.toByte(), 0xFF.toByte())) ->
                decodeStrict(bytes, 2, StandardCharsets.UTF_16BE, unitSize = 2)
            else -> decodeWithoutBom(bytes)
        }
        return sanitizeControlCharacters(raw)
    }

    /**
     * Safely decodes a fixed-size byte prefix read from disk (e.g. 32 KB format sniffing)
     * without failing or misdecoding UTF-8 as Windows-1256 when the buffer slices mid-codepoint.
     */
    fun decodePrefixSample(bytes: ByteArray, isTruncatedPrefix: Boolean): String {
        if (!isTruncatedPrefix || bytes.isEmpty()) return decode(bytes)
        return decode(trimIncompletePrefixBytes(bytes))
    }

    internal fun trimIncompletePrefixBytes(bytes: ByteArray): ByteArray {
        if (bytes.isEmpty()) return bytes
        if (bytes.startsWith(byteArrayOf(0xFF.toByte(), 0xFE.toByte(), 0x00.toByte(), 0x00.toByte())) ||
            bytes.startsWith(byteArrayOf(0x00.toByte(), 0x00.toByte(), 0xFE.toByte(), 0xFF.toByte()))
        ) {
            val aligned = 4 + ((bytes.size - 4) / 4) * 4
            return if (aligned == bytes.size) bytes else bytes.copyOf(aligned)
        }
        if (bytes.startsWith(byteArrayOf(0xFF.toByte(), 0xFE.toByte())) ||
            bytes.startsWith(byteArrayOf(0xFE.toByte(), 0xFF.toByte()))
        ) {
            val aligned = 2 + ((bytes.size - 2) / 2) * 2
            return if (aligned == bytes.size) bytes else bytes.copyOf(aligned)
        }
        val evenZeros = bytes.indices.count { it % 2 == 0 && bytes[it] == 0.toByte() }
        val oddZeros = bytes.indices.count { it % 2 == 1 && bytes[it] == 0.toByte() }
        val evenCount = (bytes.size + 1) / 2
        val oddCount = bytes.size / 2
        if ((oddCount > 0 && evenZeros >= 2 && evenZeros * 3 >= evenCount) ||
            (evenCount > 0 && oddZeros >= 2 && oddZeros * 3 >= oddCount)
        ) {
            val aligned = (bytes.size / 2) * 2
            return if (aligned == bytes.size) bytes else bytes.copyOf(aligned)
        }
        val offset = if (bytes.startsWith(byteArrayOf(0xEF.toByte(), 0xBB.toByte(), 0xBF.toByte()))) 3 else 0
        val utf8 = inspectUtf8(bytes, offset)
        if (utf8.truncatedAtEnd &&
            utf8.trailingIncompleteBytes in 1..3 &&
            bytes.size - utf8.trailingIncompleteBytes > offset
        ) {
            return bytes.copyOf(bytes.size - utf8.trailingIncompleteBytes)
        }
        return bytes
    }

    private fun decodeStrict(bytes: ByteArray, offset: Int, charset: Charset, unitSize: Int): String {
        val remaining = bytes.size - offset
        require(remaining > 0 && remaining % unitSize == 0) {
            "ملف الترجمة يحتوي على بيانات ترميز غير مكتملة"
        }
        return charset.newDecoder()
            .onMalformedInput(CodingErrorAction.REPORT)
            .onUnmappableCharacter(CodingErrorAction.REPORT)
            .decode(ByteBuffer.wrap(bytes, offset, remaining))
            .toString()
    }

    private fun decodeWithoutBom(bytes: ByteArray): String {
        // Some subtitle exporters write UTF-16 without a BOM. Detect the common
        // ASCII-compatible zero-byte pattern before falling back to legacy Arabic
        // encodings; otherwise valid UTF-16 files become unreadable mojibake.
        val evenZeros = bytes.indices.count { it % 2 == 0 && bytes[it] == 0.toByte() }
        val oddZeros = bytes.indices.count { it % 2 == 1 && bytes[it] == 0.toByte() }
        val evenCount = (bytes.size + 1) / 2
        val oddCount = bytes.size / 2
        val utf16Charset = when {
            oddCount > 0 && evenZeros >= 2 && evenZeros * 3 >= evenCount -> StandardCharsets.UTF_16BE
            evenCount > 0 && oddZeros >= 2 && oddZeros * 3 >= oddCount -> StandardCharsets.UTF_16LE
            else -> null
        }
        if (utf16Charset != null) {
            require(bytes.size % 2 == 0) { "ملف الترجمة يحتوي على بيانات ترميز غير مكتملة" }
            runCatching { decodeStrict(bytes, 0, utf16Charset, unitSize = 2) }.getOrNull()?.let { return it }
        }

        val utf8Inspection = inspectUtf8(bytes, 0)
        if (utf8Inspection.truncatedAtEnd && utf8Inspection.invalidInteriorCount == 0) {
            throw MalformedInputException(utf8Inspection.trailingIncompleteBytes)
        }
        if (utf8Inspection.validMultiByteCount >= 3 &&
            utf8Inspection.invalidInteriorCount > 0 &&
            utf8Inspection.validMultiByteCount >= utf8Inspection.invalidInteriorCount * 3
        ) {
            throw MalformedInputException(1)
        }

        val utf8 = runCatching {
            StandardCharsets.UTF_8.newDecoder()
                .onMalformedInput(CodingErrorAction.REPORT)
                .onUnmappableCharacter(CodingErrorAction.REPORT)
                .decode(ByteBuffer.wrap(bytes)).toString()
        }.getOrElse { utf8Error ->
            if (utf8Inspection.truncatedAtEnd && utf8Inspection.validMultiByteCount > 0) {
                throw utf8Error
            }
            null
        }
        if (utf8 != null) return utf8

        val arabicCandidate = runCatching { String(bytes, Charset.forName("windows-1256")) }.getOrNull()
        val westernCandidate = runCatching { String(bytes, Charset.forName("windows-1252")) }.getOrNull()
        if (arabicCandidate != null) {
            val arabicChars = arabicCandidate.count { it in '\u0600'..'\u06FF' }
            val suspiciousC1Bytes = bytes.count { (it.toInt() and 0xFF) in 0x80..0x9F }
            if (arabicChars >= 2 && arabicChars > suspiciousC1Bytes) {
                return arabicCandidate
            }
        }
        return westernCandidate ?: arabicCandidate ?: throw CharacterCodingException()
    }

    internal fun inspectUtf8(bytes: ByteArray, offset: Int = 0): Utf8Inspection {
        var i = offset
        val end = bytes.size
        var validMultiByte = 0
        var invalidInterior = 0
        var truncatedAtEnd = false
        var trailingIncomplete = 0

        while (i < end) {
            val b0 = bytes[i].toInt() and 0xFF
            if (b0 < 0x80) {
                i += 1
                continue
            }
            val expectedLength = when {
                b0 in 0xC2..0xDF -> 2
                b0 in 0xE0..0xEF -> 3
                b0 in 0xF0..0xF4 -> 4
                else -> 0
            }
            if (expectedLength == 0) {
                invalidInterior += 1
                i += 1
                continue
            }
            if (i + expectedLength > end) {
                var validPrefix = true
                for (k in 1 until (end - i)) {
                    val bk = bytes[i + k].toInt() and 0xFF
                    if (!isValidUtf8Continuation(b0, k, bk)) {
                        validPrefix = false
                        break
                    }
                }
                if (validPrefix) {
                    truncatedAtEnd = true
                    trailingIncomplete = end - i
                } else {
                    invalidInterior += 1
                }
                break
            }
            var validSeq = true
            for (k in 1 until expectedLength) {
                val bk = bytes[i + k].toInt() and 0xFF
                if (!isValidUtf8Continuation(b0, k, bk)) {
                    validSeq = false
                    break
                }
            }
            if (validSeq) {
                validMultiByte += 1
                i += expectedLength
            } else {
                invalidInterior += 1
                i += 1
            }
        }

        return Utf8Inspection(
            validMultiByteCount = validMultiByte,
            invalidInteriorCount = invalidInterior,
            truncatedAtEnd = truncatedAtEnd,
            trailingIncompleteBytes = trailingIncomplete
        )
    }

    private fun isValidUtf8Continuation(leadByte: Int, index: Int, contByte: Int): Boolean {
        if (contByte !in 0x80..0xBF) return false
        if (index == 1) {
            when (leadByte) {
                0xE0 -> if (contByte < 0xA0) return false
                0xED -> if (contByte > 0x9F) return false
                0xF0 -> if (contByte < 0x90) return false
                0xF4 -> if (contByte > 0x8F) return false
            }
        }
        return true
    }

    /** Detects a clear content signature before trusting a provider's filename or MIME hint. */
    fun detectFormat(text: String): String? {
        val normalized = text.removePrefix("\uFEFF").trimStart()
        val hasAssSection = normalized.contains("[Events]", ignoreCase = true) ||
            normalized.contains("[Script Info]", ignoreCase = true) ||
            normalized.contains("[V4+ Styles]", ignoreCase = true) ||
            normalized.contains("[V4 Styles]", ignoreCase = true)
        if (hasAssSection &&
            normalized.lineSequence().any { hasValidAssDialogueTiming(it) }
        ) {
            val isLegacySsa = Regex("""(?im)^\s*ScriptType:\s*v4\.00\s*$""").containsMatchIn(normalized) ||
                (normalized.contains("[V4 Styles]", ignoreCase = true) &&
                    !normalized.contains("[V4+ Styles]", ignoreCase = true))
            return if (isLegacySsa) "ssa" else "ass"
        }
        if (!hasTimingLine(normalized)) return null
        if (normalized.startsWith("WEBVTT", ignoreCase = true)) return "vtt"
        val vttDotTiming = Regex("""(?m)^\s*(?:\d{1,2}:)?\d{1,2}:\d{2}\.\d{3}\s*-->""")
        return if (vttDotTiming.containsMatchIn(normalized)) "vtt" else "srt"
    }

    internal fun hasValidAssDialogueTiming(line: String): Boolean {
        val trimmed = line.trimStart()
        if (!trimmed.startsWith("Dialogue:", ignoreCase = true)) return false
        val fields = splitAssDialogue(trimmed.substringAfter(':').trim(), 4) ?: return false
        val start = assTimeToMillis(cleanTimingLine(fields[1])) ?: return false
        val end = assTimeToMillis(cleanTimingLine(fields[2])) ?: return false
        return end >= start
    }

    fun splitBlocks(text: String, formatHint: String? = null): List<String> {
        val normalized = sanitizeControlCharacters(text).removePrefix("\uFEFF")
        val hint = formatHint?.lowercase(java.util.Locale.ROOT)
        if (hint == "ass" || hint == "ssa" ||
            ((normalized.contains("[Events]", ignoreCase = true) ||
                normalized.contains("[Script Info]", ignoreCase = true)) &&
                normalized.lineSequence().any { it.trimStart().startsWith("Dialogue:", ignoreCase = true) })
        ) return splitAssBlocks(normalized)
        val blocks = normalized.replace("\r\n", "\n").replace('\r', '\n')
            .split(Regex("\n[\t ]*\n"))
            .filter { it.isNotBlank() }
        val isWebVtt = blocks.firstOrNull()?.lineSequence()?.firstOrNull()
            ?.trim()?.startsWith("WEBVTT", ignoreCase = true) == true

        val resultBlocks = mutableListOf<String>()
        blocks.forEachIndexed { index, rawBlock ->
            val firstLine = rawBlock.lineSequence().firstOrNull()?.trim().orEmpty()
            if (isWebVtt && index == 0) {
                return@forEachIndexed
            }
            if (isWebVtt && (
                firstLine.startsWith("NOTE", ignoreCase = true) ||
                    firstLine.equals("STYLE", ignoreCase = true) ||
                    firstLine.equals("REGION", ignoreCase = true)
                )
            ) {
                return@forEachIndexed
            }

            val normalizedLines = rawBlock.lineSequence().map { line ->
                if (line.contains("-->") && isTimingLine(line) && !isWebVtt) {
                    canonicalizeTimingLine(line, "srt")
                } else if (line.contains("-->")) {
                    vttTimestampPattern.replace(cleanTimingLine(line)) { match ->
                        val hms = match.groupValues[1]
                        val frac = match.groupValues[2].padEnd(3, '0').take(3)
                        "$hms,$frac"
                    }
                } else {
                    line
                }
            }.toList()

            val timingIndices = normalizedLines.indices.filter { idx ->
                isTimingLine(normalizedLines[idx])
            }
            if (timingIndices.size <= 1) {
                resultBlocks += normalizedLines.joinToString("\n")
            } else {
                // Split adjacent cues that lack blank separator lines.
                var start = 0
                for (tPos in timingIndices.indices) {
                    val timingIdx = timingIndices[tPos]
                    val nextTimingIdx = timingIndices.getOrNull(tPos + 1)
                    val end = if (nextTimingIdx == null) {
                        normalizedLines.size
                    } else if (nextTimingIdx - 1 > timingIdx &&
                        normalizedLines[nextTimingIdx - 1].trim().all(Char::isDigit)
                    ) {
                        nextTimingIdx - 1
                    } else {
                        nextTimingIdx
                    }
                    if (end > start) {
                        resultBlocks += normalizedLines.subList(start, end).joinToString("\n")
                    }
                    start = end
                }
            }
        }
        return resultBlocks
    }

    /**
     * Converts ASS/SSA Dialogue events to timestamp-preserving SRT cue blocks.
     * The Text field is allowed to contain commas, so it is split only after
     * all preceding columns described by the [Events] Format line.
     */
    private fun splitAssBlocks(text: String): List<String> {
        var eventFields = listOf(
            "layer", "start", "end", "style", "name",
            "marginl", "marginr", "marginv", "effect", "text"
        )
        val cues = mutableListOf<String>()
        var inEvents = !text.contains("[Events]", ignoreCase = true)
        text.lineSequence().forEach { rawLine ->
            val line = rawLine.trimEnd()
            if (line.trim().startsWith("[", ignoreCase = true) &&
                line.trim().endsWith("]", ignoreCase = true)
            ) {
                inEvents = line.trim().equals("[Events]", ignoreCase = true)
                return@forEach
            }
            if (!inEvents) return@forEach
            val trimmed = line.trim()
            if (trimmed.startsWith("Format:", ignoreCase = true)) {
                eventFields = trimmed.substringAfter(':')
                    .split(',').map { it.trim().lowercase(java.util.Locale.ROOT) }
                return@forEach
            }
            if (!trimmed.startsWith("Dialogue:", ignoreCase = true)) return@forEach
            val values = splitAssDialogue(trimmed.substringAfter(':').trim(), eventFields.size)
                ?: return@forEach
            val startIndex = eventFields.indexOf("start")
            val endIndex = eventFields.indexOf("end")
            val textIndex = eventFields.indexOf("text")
            if (startIndex < 0 || endIndex < 0 || textIndex < 0 ||
                maxOf(startIndex, endIndex, textIndex) >= values.size
            ) return@forEach
            val startMs = assTimeToMillis(cleanTimingLine(values[startIndex])) ?: return@forEach
            val endMs = assTimeToMillis(cleanTimingLine(values[endIndex])) ?: return@forEach
            if (endMs < startMs) return@forEach
            val start = formatMillisTimestamp(startMs, ',')
            val end = formatMillisTimestamp(endMs, ',')
            val dialogue = values[textIndex]
                .replace(markupPattern, "")
                .trim()
            if (dialogue.replace(assOverridePattern, "").isBlank()) return@forEach
            cues += (cues.size + 1).toString() + "\n" + start + " --> " + end + "\n" + dialogue
        }
        return cues
    }

    private fun splitAssDialogue(raw: String, fieldCount: Int): List<String>? {
        if (fieldCount < 3) return null
        val result = ArrayList<String>(fieldCount)
        var offset = 0
        repeat(fieldCount - 1) {
            val comma = raw.indexOf(',', offset)
            if (comma < 0) return null
            result += raw.substring(offset, comma).trim()
            offset = comma + 1
        }
        result += raw.substring(offset).trim()
        return result.takeIf { it.size == fieldCount }
    }

    private fun assTimeToMillis(raw: String): Long? {
        val match = assTimestampPattern.matchEntire(raw.trim()) ?: return null
        val hours = match.groupValues[1].toLongOrNull() ?: return null
        val minutes = match.groupValues[2].toLongOrNull() ?: return null
        val seconds = match.groupValues[3].toLongOrNull() ?: return null
        val fractionRaw = match.groupValues[4]
        val millis = when (fractionRaw.length) {
            1 -> (fractionRaw.toLongOrNull() ?: return null) * 100L
            2 -> (fractionRaw.toLongOrNull() ?: return null) * 10L
            else -> fractionRaw.take(3).toLongOrNull() ?: return null
        }
        if (hours < 0L || minutes > 59L || seconds > 59L) return null
        return hours * 3_600_000L + minutes * 60_000L + seconds * 1_000L + millis
    }

    fun timingLineIndex(lines: List<String>): Int =
        lines.indexOfFirst(::isTimingLine)

    fun maskMarkup(text: String): Pair<String, List<String>> {
        val tags = mutableListOf<String>()
        val masked = protectedMarkupPattern.replace(text) { match ->
            val index = tags.size
            tags += match.value
            "§T$index§"
        }
        return masked to tags
    }

    fun restoreMarkup(text: String, tags: List<String>): String {
        var restored = text
        tags.forEachIndexed { index, tag ->
            val safeReplacement = Regex.escapeReplacement(tag)
            restored = Regex("""§\s*T\s*$index\s*§""", RegexOption.IGNORE_CASE).replace(restored, safeReplacement)
        }
        return restored
    }

    private fun ByteArray.startsWith(prefix: ByteArray): Boolean =
        size >= prefix.size && prefix.indices.all { this[it] == prefix[it] }
}
