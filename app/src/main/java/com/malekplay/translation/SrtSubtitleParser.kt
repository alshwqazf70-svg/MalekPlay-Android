package com.malekplay.translation

import java.nio.ByteBuffer
import java.nio.CharBuffer
import java.nio.charset.Charset
import java.nio.charset.CodingErrorAction
import java.nio.charset.StandardCharsets
import java.util.Locale

/** Small, deterministic SRT/VTT/ASS/SSA parser helpers kept independent from ML Kit for unit testing. */
internal object SrtSubtitleParser {
    private val timingPattern = Regex(
        """^\s*((?:\d{1,3}:)?[0-5]?\d:[0-5]\d(?:[,.]\d{1,4}|:\d{1,2})?)\s*-->\s*((?:\d{1,3}:)?[0-5]?\d:[0-5]\d(?:[,.]\d{1,4}|:\d{1,2})?)(?:\s+.*)?\s*$"""
    )
    private val invisibleDirectionMarks = Regex("""[\u0000\u200B-\u200F\u202A-\u202E\u2066-\u2069\uFEFF\u00A0\u061C]""")
    private val invalidControlChars = Regex("""[\u0000-\u0008\u000B\u000C\u000E-\u001F\u007F]""")
    private val vttTimestampPattern = Regex("""((?:\d{1,3}:)?\d{1,2}:\d{1,2})\.(\d{1,4})""")
    private val assOverridePattern = Regex("""\{\\[^}]*\}""")
    private val assTimestampPattern = Regex("""^(\d+):(\d{2}):(\d{2})[.,](\d{1,3})$""")

    internal enum class Utf8Status {
        VALID,
        TRUNCATED,
        CORRUPT_UTF8,
        NOT_UTF8
    }

    internal data class Utf8CheckResult(
        val status: Utf8Status,
        val text: String? = null
    )

    fun cleanTimingLine(line: String): String =
        invisibleDirectionMarks.replace(line, " ").map { char ->
            when (char) {
                in '\u0660'..'\u0669' -> ('0'.code + char.code - '\u0660'.code).toChar()
                in '\u06F0'..'\u06F9' -> ('0'.code + char.code - '\u06F0'.code).toChar()
                else -> char
            }
        }.joinToString("")
            .replace(Regex("""\s+"""), " ")
            .trim()

    fun isTimingLine(line: String): Boolean {
        val cleaned = cleanTimingLine(line)
        if (!cleaned.contains("-->")) return false
        val match = timingPattern.matchEntire(cleaned) ?: return false
        val startMs = parseFlexibleTimestampMillis(match.groupValues[1]) ?: return false
        val endMs = parseFlexibleTimestampMillis(match.groupValues[2]) ?: return false
        return endMs >= startMs
    }

    fun hasTimingLine(text: String): Boolean =
        text.lineSequence().any(::isTimingLine)

    internal fun isCueIndexLine(line: String): Boolean {
        val cleaned = cleanTimingLine(line)
        return cleaned.isNotEmpty() && cleaned.all(Char::isDigit)
    }

    /** Normalizes any valid SRT/colon-frame/dot timing line into Media3-safe `HH:MM:SS,mmm --> HH:MM:SS,mmm`. */
    internal fun normalizeSrtTimingLine(line: String): String {
        val cleaned = cleanTimingLine(line)
        val match = timingPattern.matchEntire(cleaned) ?: return cleaned
        val startMs = parseFlexibleTimestampMillis(match.groupValues[1]) ?: return cleaned
        val endMs = parseFlexibleTimestampMillis(match.groupValues[2]) ?: return cleaned
        return "${formatMillisAsSrt(startMs)} --> ${formatMillisAsSrt(endMs)}"
    }

    internal fun parseFlexibleTimestampMillis(raw: String): Long? {
        val cleaned = cleanTimingLine(raw)
        var fractionMs = 0L
        var mainPart = cleaned

        val commaOrDot = cleaned.indexOfAny(charArrayOf(',', '.'))
        if (commaOrDot >= 0) {
            mainPart = cleaned.substring(0, commaOrDot)
            val fracRaw = cleaned.substring(commaOrDot + 1)
            if (fracRaw.isEmpty() || !fracRaw.all(Char::isDigit)) return null
            fractionMs = fracRaw.take(3).padEnd(3, '0').toLongOrNull() ?: return null
        } else {
            val parts = cleaned.split(':')
            if (parts.size == 4) {
                val frames = parts[3].toLongOrNull() ?: return null
                if (frames !in 0..99) return null
                fractionMs = (frames * 10L).coerceAtMost(999L)
                mainPart = "${parts[0]}:${parts[1]}:${parts[2]}"
            }
        }

        val fields = mainPart.split(':')
        val hours: Long
        val minutes: Long
        val seconds: Long
        when (fields.size) {
            2 -> {
                hours = 0L
                minutes = fields[0].toLongOrNull() ?: return null
                seconds = fields[1].toLongOrNull() ?: return null
            }
            3 -> {
                hours = fields[0].toLongOrNull() ?: return null
                minutes = fields[1].toLongOrNull() ?: return null
                seconds = fields[2].toLongOrNull() ?: return null
            }
            else -> return null
        }
        if (hours < 0 || minutes !in 0..59 || seconds !in 0..59) return null
        return hours * 3_600_000L + minutes * 60_000L + seconds * 1_000L + fractionMs
    }

    private fun formatMillisAsSrt(totalMillis: Long): String {
        val safe = totalMillis.coerceAtLeast(0L)
        val hours = safe / 3_600_000L
        val minutes = (safe / 60_000L) % 60L
        val seconds = (safe / 1_000L) % 60L
        val millis = safe % 1_000L
        return "%02d:%02d:%02d,%03d".format(Locale.ROOT, hours, minutes, seconds, millis)
    }

    internal fun sanitizeDecodedText(raw: String): String =
        invalidControlChars.replace(raw, "")

    /**
     * Inspects whether [bytes] from [offset] is valid complete UTF-8, truncated UTF-8 at EOF,
     * corrupted multi-byte UTF-8 (which must NOT fall back to Windows-1256 mojibake), or legacy 8-bit text.
     */
    internal fun inspectUtf8(bytes: ByteArray, offset: Int = 0): Utf8CheckResult {
        val length = bytes.size - offset
        if (length <= 0) return Utf8CheckResult(Utf8Status.VALID, "")
        val decoder = StandardCharsets.UTF_8.newDecoder()
            .onMalformedInput(CodingErrorAction.REPORT)
            .onUnmappableCharacter(CodingErrorAction.REPORT)
        val inBuf = ByteBuffer.wrap(bytes, offset, length)
        val outBuf = CharBuffer.allocate(length + 4)

        val step = decoder.decode(inBuf, outBuf, false)
        if (step.isUnderflow) {
            if (!inBuf.hasRemaining()) {
                val flush = decoder.decode(inBuf, outBuf, true)
                if (!flush.isError) {
                    decoder.flush(outBuf)
                    outBuf.flip()
                    return Utf8CheckResult(Utf8Status.VALID, sanitizeDecodedText(outBuf.toString()))
                }
            }
            // Incomplete multi-byte UTF-8 sequence cut off at EOF!
            return Utf8CheckResult(Utf8Status.TRUNCATED)
        }

        val (validMultiByte, invalidHighByte) = countUtf8MultiByteRatio(bytes, offset)
        return if (offset > 0 || (validMultiByte >= 3 && validMultiByte >= invalidHighByte * 2)) {
            Utf8CheckResult(Utf8Status.CORRUPT_UTF8)
        } else {
            Utf8CheckResult(Utf8Status.NOT_UTF8)
        }
    }

    private fun countUtf8MultiByteRatio(bytes: ByteArray, offset: Int): Pair<Int, Int> {
        var validMulti = 0
        var invalidHigh = 0
        var i = offset
        while (i < bytes.size) {
            val b0 = bytes[i].toInt() and 0xFF
            when {
                b0 < 0x80 -> i++
                b0 in 0xC2..0xDF -> {
                    if (i + 1 < bytes.size && (bytes[i + 1].toInt() and 0xC0) == 0x80) {
                        validMulti++
                        i += 2
                    } else {
                        invalidHigh++
                        i++
                    }
                }
                b0 in 0xE0..0xEF -> {
                    if (i + 2 < bytes.size &&
                        (bytes[i + 1].toInt() and 0xC0) == 0x80 &&
                        (bytes[i + 2].toInt() and 0xC0) == 0x80
                    ) {
                        validMulti++
                        i += 3
                    } else {
                        invalidHigh++
                        i++
                    }
                }
                b0 in 0xF0..0xF4 -> {
                    if (i + 3 < bytes.size &&
                        (bytes[i + 1].toInt() and 0xC0) == 0x80 &&
                        (bytes[i + 2].toInt() and 0xC0) == 0x80 &&
                        (bytes[i + 3].toInt() and 0xC0) == 0x80
                    ) {
                        validMulti++
                        i += 4
                    } else {
                        invalidHigh++
                        i++
                    }
                }
                else -> {
                    invalidHigh++
                    i++
                }
            }
        }
        return validMulti to invalidHigh
    }

    fun decode(bytes: ByteArray): String {
        require(bytes.isNotEmpty()) { "ملف الترجمة فارغ" }
        return when {
            bytes.startsWith(byteArrayOf(0xEF.toByte(), 0xBB.toByte(), 0xBF.toByte())) -> {
                val utf8 = inspectUtf8(bytes, 3)
                require(utf8.status == Utf8Status.VALID) {
                    "ملف الترجمة مبتور أو يحتوي على بيانات ترميز غير مكتملة"
                }
                utf8.text.orEmpty()
            }
            bytes.startsWith(byteArrayOf(0xFF.toByte(), 0xFE.toByte(), 0x00.toByte(), 0x00.toByte())) ->
                decodeStrict(bytes, 4, Charset.forName("UTF-32LE"), unitSize = 4)
            bytes.startsWith(byteArrayOf(0x00.toByte(), 0x00.toByte(), 0xFE.toByte(), 0xFF.toByte())) ->
                decodeStrict(bytes, 4, Charset.forName("UTF-32BE"), unitSize = 4)
            bytes.startsWith(byteArrayOf(0xFF.toByte(), 0xFE.toByte())) ->
                decodeStrict(bytes, 2, StandardCharsets.UTF_16LE, unitSize = 2)
            bytes.startsWith(byteArrayOf(0xFE.toByte(), 0xFF.toByte())) ->
                decodeStrict(bytes, 2, StandardCharsets.UTF_16BE, unitSize = 2)
            else -> decodeWithoutBom(bytes)
        }
    }

    private fun decodeStrict(bytes: ByteArray, offset: Int, charset: Charset, unitSize: Int = 2): String {
        require((bytes.size - offset) % unitSize == 0) {
            "ملف الترجمة يحتوي على بيانات ترميز غير مكتملة"
        }
        val decoded = charset.newDecoder()
            .onMalformedInput(CodingErrorAction.REPORT)
            .onUnmappableCharacter(CodingErrorAction.REPORT)
            .decode(ByteBuffer.wrap(bytes, offset, bytes.size - offset))
            .toString()
        return sanitizeDecodedText(decoded)
    }

    private fun decodeWithoutBom(bytes: ByteArray): String {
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
            return decodeStrict(bytes, 0, utf16Charset, unitSize = 2)
        }

        val utf8 = inspectUtf8(bytes, 0)
        when (utf8.status) {
            Utf8Status.VALID -> return utf8.text.orEmpty()
            Utf8Status.TRUNCATED, Utf8Status.CORRUPT_UTF8 ->
                throw IllegalArgumentException("ملف الترجمة مبتور أو يحتوي على بيانات ترميز غير مكتملة")
            Utf8Status.NOT_UTF8 -> Unit
        }

        val decoded = runCatching {
            val win1256 = String(bytes, Charset.forName("windows-1256"))
            val win1252 = String(bytes, Charset.forName("windows-1252"))
            val arabicCount = win1256.count { it in '\u0621'..'\u064A' || it in '\u0671'..'\u06D3' }
            if (arabicCount >= 2) win1256 else win1252
        }.getOrElse {
            String(bytes, Charset.forName("windows-1252"))
        }
        return sanitizeDecodedText(decoded)
    }

    /** Detects a clear content signature before trusting a provider's filename or MIME hint. */
    fun detectFormat(text: String): String? {
        val normalized = sanitizeDecodedText(text).removePrefix("\uFEFF").trimStart()
        if (normalized.contains("[Events]", ignoreCase = true) &&
            normalized.lineSequence().any { it.trimStart().startsWith("Dialogue:", ignoreCase = true) }
        ) {
            val isLegacySsa = Regex("""(?im)^\s*ScriptType:\s*v4\.00\s*$""").containsMatchIn(normalized)
            return if (isLegacySsa) "ssa" else "ass"
        }
        if (!hasTimingLine(normalized)) return null
        if (normalized.startsWith("WEBVTT", ignoreCase = true)) return "vtt"
        val vttDotTiming = Regex("""(?m)^\s*(?:\d{1,2}:)?[0-5]?\d:[0-5]\d\.\d{3}\s*-->""")
        return if (vttDotTiming.containsMatchIn(normalized)) "vtt" else "srt"
    }

    fun splitBlocks(text: String, formatHint: String? = null): List<String> {
        val normalized = sanitizeDecodedText(text).removePrefix("\uFEFF")
        val hint = formatHint?.lowercase(Locale.ROOT)
        if (hint == "ass" || hint == "ssa" ||
            (normalized.contains("[Events]", ignoreCase = true) &&
                normalized.lineSequence().any { it.trimStart().startsWith("Dialogue:", ignoreCase = true) })
        ) {
            return splitAssBlocks(normalized)
        }
        val blocks = normalized.replace("\r\n", "\n").replace('\r', '\n')
            .split(Regex("\n[\t ]*\n"))
            .filter { it.isNotBlank() }
        val isWebVtt = blocks.firstOrNull()?.lineSequence()?.firstOrNull()
            ?.trim()?.startsWith("WEBVTT", ignoreCase = true) == true

        val resultBlocks = mutableListOf<String>()
        blocks.forEachIndexed { index, rawBlock ->
            val firstLine = rawBlock.lineSequence().firstOrNull()?.trim().orEmpty()
            if (isWebVtt && index == 0) {
                // Handle compact WebVTT files that omit a blank line right after WEBVTT header.
                val rawLines = rawBlock.lines()
                val firstTiming = rawLines.indexOfFirst(::isTimingLine)
                if (firstTiming <= 0) return@forEachIndexed
                val startIdx = if (firstTiming >= 2 && rawLines[firstTiming - 1].isNotBlank() &&
                    !rawLines[firstTiming - 1].trim().startsWith("WEBVTT", ignoreCase = true)
                ) firstTiming - 1 else firstTiming
                val subBlock = rawLines.drop(startIdx).joinToString("\n")
                resultBlocks += normalizeAndSplitSingleBlock(subBlock)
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

            resultBlocks += normalizeAndSplitSingleBlock(rawBlock)
        }
        return resultBlocks
    }

    private fun normalizeAndSplitSingleBlock(rawBlock: String): List<String> {
        val normalizedLines = rawBlock.lineSequence().map { line ->
            if (cleanTimingLine(line).contains("-->")) {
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
            return listOf(normalizedLines.joinToString("\n"))
        }

        val out = mutableListOf<String>()
        var start = 0
        for (tPos in timingIndices.indices) {
            val timingIdx = timingIndices[tPos]
            val nextTimingIdx = timingIndices.getOrNull(tPos + 1)
            val end = if (nextTimingIdx == null) {
                normalizedLines.size
            } else if (nextTimingIdx - 1 > timingIdx && isCueIndexLine(normalizedLines[nextTimingIdx - 1])) {
                nextTimingIdx - 1
            } else {
                nextTimingIdx
            }
            if (end > start) {
                out += normalizedLines.subList(start, end).joinToString("\n")
            }
            start = end
        }
        return out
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
        var inEvents = false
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
                    .split(',').map { it.trim().lowercase(Locale.ROOT) }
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
            val start = assTimeToSrt(values[startIndex]) ?: return@forEach
            val end = assTimeToSrt(values[endIndex]) ?: return@forEach
            val startMs = parseFlexibleTimestampMillis(start) ?: return@forEach
            val endMs = parseFlexibleTimestampMillis(end) ?: return@forEach
            if (endMs < startMs) return@forEach
            val dialogue = values[textIndex]
                .replace(Regex("""<[^>]*>"""), "")
                .trim()
            val visibleDialogue = assOverridePattern.replace(dialogue, "")
                .replace(Regex("""\\[NnHh]"""), " ")
                .trim()
            if (dialogue.isBlank() || visibleDialogue.isBlank()) return@forEach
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

    internal fun assTimeToSrt(raw: String): String? {
        val cleaned = cleanTimingLine(raw)
        val match = assTimestampPattern.matchEntire(cleaned) ?: return null
        val hours = match.groupValues[1].toLongOrNull() ?: return null
        val minutes = match.groupValues[2].toLongOrNull() ?: return null
        val seconds = match.groupValues[3].toLongOrNull() ?: return null
        val fracRaw = match.groupValues[4]
        val fracMillis = when (fracRaw.length) {
            1 -> (fracRaw.toLongOrNull() ?: return null) * 100L
            2 -> (fracRaw.toLongOrNull() ?: return null) * 10L
            else -> fracRaw.take(3).toLongOrNull() ?: return null
        }
        if (minutes > 59 || seconds > 59) return null
        val millis = hours * 3_600_000L + minutes * 60_000L + seconds * 1_000L + fracMillis
        val totalHours = millis / 3_600_000L
        val totalMinutes = (millis / 60_000L) % 60L
        val totalSeconds = (millis / 1_000L) % 60L
        val remainder = millis % 1_000L
        return "%02d:%02d:%02d,%03d".format(
            Locale.ROOT, totalHours, totalMinutes, totalSeconds, remainder
        )
    }

    fun timingLineIndex(lines: List<String>): Int =
        lines.indexOfFirst(::isTimingLine)

    fun maskMarkup(text: String): Pair<String, List<String>> {
        val tags = mutableListOf<String>()
        val protectedMarkup = Regex("""<[^>]+>|\{\\[^}]*\}|\\[NnHh]""")
        val masked = protectedMarkup.replace(text) { match ->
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
