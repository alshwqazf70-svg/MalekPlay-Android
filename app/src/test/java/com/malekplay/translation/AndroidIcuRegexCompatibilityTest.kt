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
        val rawRegexCall = Regex("""Regex\(\s*"{3}(.*?)"{3}""", setOf(RegexOption.DOT_MATCHES_ALL))
        val rawToRegexCall = Regex(""""{3}(.*?)"{3}\.toRegex\(""", setOf(RegexOption.DOT_MATCHES_ALL))
        val stdRegexCall = Regex("""Regex\(\s*"((?:\\.|[^"\\])*)"""")
        val stdToRegexCall = Regex(""""((?:\\.|[^"\\])*)"\.toRegex\(""")

        for (root in roots) {
            root.walkTopDown()
                .filter { it.isFile && it.extension == "kt" }
                .forEach { file ->
                    val content = file.readText()
                    val extractedPatterns = buildList {
                        rawRegexCall.findAll(content).forEach { add(it.groupValues[1]) }
                        rawToRegexCall.findAll(content).forEach { add(it.groupValues[1]) }
                        stdRegexCall.findAll(content).forEach {
                            add(unescapeKotlinStringLiteral(it.groupValues[1]))
                        }
                        stdToRegexCall.findAll(content).forEach {
                            add(unescapeKotlinStringLiteral(it.groupValues[1]))
                        }
                    }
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
