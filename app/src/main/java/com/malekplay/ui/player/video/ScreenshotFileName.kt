package com.malekplay.ui.player.video

/** Unicode letters/numbers survive; separators, control/format characters and punctuation do not. */
internal fun screenshotSafeTitle(title: String): String {
    val output = StringBuilder()
    var index = 0
    var count = 0
    while (index < title.length && count < 48) {
        val codePoint = title.codePointAt(index)
        index += Character.charCount(codePoint)
        if (Character.isLetterOrDigit(codePoint) || codePoint == ' '.code ||
            codePoint == '-'.code || codePoint == '_'.code
        ) {
            output.appendCodePoint(codePoint)
            count++
        }
    }
    return output.toString().trim().ifBlank { "frame" }
}
