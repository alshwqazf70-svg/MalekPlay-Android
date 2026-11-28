package com.malekplay.translation

import com.malekplay.network.extractPreviewLines
import java.io.File
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Guards against unescaped closing curly braces (`}`) inside Kotlin `Regex(...)` / `.toRegex()`
 * patterns across the codebase. OpenJDK's `java.util.regex.Pattern` permits lone `}` outside a
 * `{m,n}` quantifier, whereas Android ART's ICU regex engine throws `PatternSyntaxException`
 * during class initialization (`ExceptionInInitializerError` -> `NoClassDefFoundError:
 * com.malekplay.translation.SrtSubtitleParser`).
 */
class AndroidIcuRegexCompatibilityTest {

    @Test
    fun allProjectKotlinRegexPatternsEscapeNonQuantifierClosingBracesForAndroidIcu() {
        val roots = listOf(
            resolveDir("app/src/main/java", "src/main/java"),
            resolveDir("ass-media-local/src/main/java", "../ass-media-local/src/main/java")
        ).filter(File::exists)
        assertTrue("Expected main source directories to exist", roots.isNotEmpty())

        val violations = mutableListOf<String>()

        for (root in roots) {
            root.walkTopDown()
                .filter { it.isFile && it.extension == "kt" }
                .forEach { file ->
                    val content = file.readText()
                    val extractedPatterns = extractKotlinRegexPatterns(content)
                    for (pattern in extractedPatterns) {
                        val issue = findUnescapedIcuClosingBrace(pattern)
                        if (issue != null) {
                            violations += "${file.path}: $issue in pattern `$pattern`"
                        }
                    }
                }
        }

        assertEquals(
            "Found regex patterns that would throw PatternSyntaxException on Android ICU:\n" +
                violations.joinToString("\n"),
            emptyList<String>(),
            violations
        )
    }

    @Test
    fun srtSubtitleParserAndPreviewExtractorHandleAssOverrideBracesWithoutCrash() {
        val assOverrideText = """{\an8}{\i1}مرحباً بكم{\i0} في العرض"""
        val (masked, tags) = SrtSubtitleParser.maskMarkup(assOverrideText)
        assertTrue(tags.isNotEmpty())
        assertEquals(assOverrideText, SrtSubtitleParser.restoreMarkup(masked, tags))

        val srtBytes = (
            "1\n" +
                "00:00:01,000 --> 00:00:03,500\n" +
                "{\\an8}مرحباً من ملف SRT مع وسم تنسيق\n"
            ).toByteArray(Charsets.UTF_8)
        val preview = extractPreviewLines(srtBytes, "srt", maxCues = 2, preferArabicLegacy = true)
        assertEquals(listOf("[00:00:01,000] مرحباً من ملف SRT مع وسم تنسيق"), preview)
    }

    private fun resolveDir(primary: String, fallback: String): File {
        val first = File(primary)
        return if (first.exists()) first else File(fallback)
    }

    /**
     * Linear O(N) non-recursive Kotlin token scanner that extracts string literals passed to
     * `Regex(...)` or followed by `.toRegex(...)` without `java.util.regex.Pattern` stack recursion.
     */
    private fun extractKotlinRegexPatterns(source: String): List<String> {
        val results = mutableListOf<String>()
        var i = 0
        val n = source.length

        fun skipWs(from: Int): Int {
            var p = from
            while (p < n && source[p].isWhitespace()) p++
            return p
        }

        fun readStringLiteralAt(pos: Int): Pair<String, Int>? {
            if (pos >= n || source[pos] != '"') return null
            if (pos + 2 < n && source[pos + 1] == '"' && source[pos + 2] == '"') {
                var p = pos + 3
                while (p + 2 < n) {
                    if (source[p] == '"' && source[p + 1] == '"' && source[p + 2] == '"') {
                        var endQuote = p + 3
                        while (endQuote < n && source[endQuote] == '"') endQuote++
                        val body = source.substring(pos + 3, endQuote - 3)
                        return body to endQuote
                    }
                    p++
                }
                return null
            }
            var p = pos + 1
            val raw = StringBuilder()
            while (p < n) {
                val c = source[p]
                if (c == '\\' && p + 1 < n) {
                    raw.append(c).append(source[p + 1])
                    p += 2
                } else if (c == '"') {
                    return unescapeKotlinStringLiteral(raw.toString()) to (p + 1)
                } else if (c == '\n') {
                    return null
                } else {
                    raw.append(c)
                    p++
                }
            }
            return null
        }

        while (i < n) {
            // Skip single-line and block comments so commented text isn't treated as code
            if (i + 1 < n && source[i] == '/' && source[i + 1] == '/') {
                while (i < n && source[i] != '\n') i++
                continue
            }
            if (i + 1 < n && source[i] == '/' && source[i + 1] == '*') {
                i += 2
                while (i + 1 < n && !(source[i] == '*' && source[i + 1] == '/')) i++
                i += 2
                continue
            }
            if (source.startsWith("Regex", i) &&
                (i == 0 || (!source[i - 1].isLetterOrDigit() && source[i - 1] != '_')) &&
                (i + 5 >= n || (!source[i + 5].isLetterOrDigit() && source[i + 5] != '_'))
            ) {
                val openParen = skipWs(i + 5)
                if (openParen < n && source[openParen] == '(') {
                    val argStart = skipWs(openParen + 1)
                    val parsed = readStringLiteralAt(argStart)
                    if (parsed != null) {
                        results += parsed.first
                        i = parsed.second
                        continue
                    }
                }
            }
            if (source[i] == '"') {
                val parsed = readStringLiteralAt(i)
                if (parsed != null) {
                    val afterLit = skipWs(parsed.second)
                    if (source.startsWith(".toRegex(", afterLit)) {
                        results += parsed.first
                    }
                    i = parsed.second
                    continue
                }
            }
            i++
        }
        return results
    }

    private fun unescapeKotlinStringLiteral(raw: String): String {
        val sb = StringBuilder(raw.length)
        var i = 0
        while (i < raw.length) {
            val ch = raw[i]
            if (ch == '\\' && i + 1 < raw.length) {
                when (val next = raw[i + 1]) {
                    '\\' -> { sb.append('\\'); i += 2 }
                    '"' -> { sb.append('"'); i += 2 }
                    'n' -> { sb.append('\n'); i += 2 }
                    'r' -> { sb.append('\r'); i += 2 }
                    't' -> { sb.append('\t'); i += 2 }
                    'u' -> {
                        if (i + 5 < raw.length) {
                            val hex = raw.substring(i + 2, i + 6)
                            val code = hex.toIntOrNull(16)
                            if (code != null) {
                                sb.append(code.toChar())
                                i += 6
                                continue
                            }
                        }
                        sb.append(ch)
                        i++
                    }
                    else -> {
                        sb.append(next)
                        i += 2
                    }
                }
            } else {
                sb.append(ch)
                i++
            }
        }
        return sb.toString()
    }

    private fun findUnescapedIcuClosingBrace(pattern: String): String? {
        var inCharClass = false
        var escaped = false
        var openQuantifierIndex = -1
        var openUnicodePropIndex = -1
        var templateBraceDepth = 0
        var idx = 0
        while (idx < pattern.length) {
            val ch = pattern[idx]
            if (templateBraceDepth > 0) {
                if (ch == '{') templateBraceDepth++
                else if (ch == '}') templateBraceDepth--
                idx++
                continue
            }
            if (escaped) {
                if ((ch == 'p' || ch == 'P') && idx + 1 < pattern.length && pattern[idx + 1] == '{') {
                    openUnicodePropIndex = idx + 1
                }
                escaped = false
                idx++
                continue
            }
            if (ch == '\\') {
                escaped = true
                idx++
                continue
            }
            // Skip Kotlin string template interpolation `${...}` which is expanded before Regex(...)
            if (ch == '$' && idx + 1 < pattern.length && pattern[idx + 1] == '{') {
                templateBraceDepth = 1
                idx += 2
                continue
            }
            if (inCharClass) {
                if (ch == ']') inCharClass = false
                idx++
                continue
            }
            if (ch == '[') {
                inCharClass = true
                idx++
                continue
            }
            if (idx == openUnicodePropIndex) {
                idx++
                continue
            }
            if (openUnicodePropIndex >= 0 && ch == '}') {
                openUnicodePropIndex = -1
                idx++
                continue
            }
            if (ch == '{') {
                openQuantifierIndex = idx
                idx++
                continue
            }
            if (ch == '}') {
                if (openQuantifierIndex < 0) {
                    return "Unescaped '}' at index $idx without matching quantifier"
                }
                val inside = pattern.substring(openQuantifierIndex + 1, idx)
                val validQuantifier = inside.matches(Regex("""\d+(?:,\d*)?"""))
                openQuantifierIndex = -1
                if (!validQuantifier) {
                    return "Non-quantifier '{$inside}' must escape braces for Android ICU"
                }
            }
            idx++
        }
        return null
    }
}
