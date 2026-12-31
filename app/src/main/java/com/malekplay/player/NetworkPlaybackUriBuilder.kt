package com.malekplay.player

import android.net.Uri
import com.malekplay.network.NetworkEntry
import com.malekplay.network.NetworkProfile
import com.malekplay.network.NetworkProtocol

/**
 * Builds credential-free Media3 Uris for SMB/SFTP entries.
 *
 * The profile id is the URI authority; the server address and credentials are
 * resolved from private app storage by NetworkMediaDataSource.
 */
object NetworkPlaybackUriBuilder {
    fun build(profile: NetworkProfile, entry: NetworkEntry): Uri {
        require(!entry.isDirectory) { "A folder cannot be played" }
        require(profile.protocol == NetworkProtocol.SMB || profile.protocol == NetworkProtocol.SFTP) {
            "This builder only supports SMB and SFTP sources"
        }

        val rawSegments = entry.path.split('/').filter { it.isNotBlank() }
        require(rawSegments.isNotEmpty()) { "The file path is empty" }
        val pathLength = rawSegments.sumOf { it.length } + (rawSegments.size - 1).coerceAtLeast(0)
        require(
            rawSegments.size <= NetworkPathPolicy.MAX_SEGMENTS &&
                rawSegments.all { it.length <= NetworkPathPolicy.MAX_SEGMENT_LENGTH } &&
                pathLength <= NetworkPathPolicy.MAX_PATH_LENGTH
        ) { "The file path exceeds the allowed limits" }
        require(rawSegments.none { segment ->
            segment == "." || segment == ".." ||
                segment.contains('\\') ||
                segment.any { it.isISOControl() }
        }) { "The file path is invalid" }

        if (profile.protocol == NetworkProtocol.SMB) {
            val share = profile.rootPath.trim('/').substringBefore('/')
            require(share.isNotBlank()) { "The SMB share name is not set" }
            require(rawSegments.size >= 2 && rawSegments.first() == share) {
                "An SMB path must start with the saved share and include the file name"
            }
        }

        return Uri.Builder()
            .scheme(if (profile.protocol == NetworkProtocol.SMB) "maleksmb" else "maleksftp")
            .authority(profile.id)
            .apply { rawSegments.forEach { appendPath(it) } }
            .build()
    }
}
