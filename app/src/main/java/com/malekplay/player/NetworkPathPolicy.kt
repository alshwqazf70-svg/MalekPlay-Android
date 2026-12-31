package com.malekplay.player

import android.net.Uri
import java.io.IOException

/** Validates decoded URI segments before they reach SMBJ or SSHJ. */
internal object NetworkPathPolicy {
    const val MAX_SEGMENTS = 128
    const val MAX_SEGMENT_LENGTH = 255
    const val MAX_PATH_LENGTH = 4096

    fun validateSegments(segments: List<String>) {
        val totalLength = segments.sumOf { it.length } + (segments.size - 1).coerceAtLeast(0)
        if (segments.isEmpty() ||
            segments.size > MAX_SEGMENTS ||
            totalLength > MAX_PATH_LENGTH ||
            segments.any { segment ->
                segment.isEmpty() ||
                    segment.length > MAX_SEGMENT_LENGTH ||
                    segment == "." ||
                    segment == ".." ||
                    segment.contains('/') ||
                    segment.contains('\\') ||
                    segment.any { it.isISOControl() }
            }
        ) {
            throw IOException("Network file path contains an unsafe component or exceeds the allowed limits")
        }
    }
}

/** Reject generic cleartext network playback; DLNA uses its separately validated LAN-only scheme. */
internal fun validatePlaybackTransportScheme(scheme: String?) {
    if (scheme.equals("http", ignoreCase = true)) {
        throw IOException("Plain HTTP playback is not allowed; use HTTPS or a discovered local DLNA source.")
    }
}

/**
 * Accepts only the internal credential-free URI shape:
 * scheme://profile-id/path/to/file
 */
internal fun validateNetworkPlaybackUri(uri: Uri): String {
    val profileId = uri.host
        ?.takeIf { it.matches(Regex("[A-Za-z0-9_-]{1,64}")) }
        ?: throw IOException("Invalid network source identifier")

    if (uri.userInfo != null || uri.port != -1 || uri.query != null || uri.fragment != null) {
        throw IOException("Network playback URI contains disallowed credentials or components")
    }

    NetworkPathPolicy.validateSegments(uri.pathSegments)
    return profileId
}
