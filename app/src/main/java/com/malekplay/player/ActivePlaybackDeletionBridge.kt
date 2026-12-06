package com.malekplay.player

import android.net.Uri
import androidx.media3.common.Player
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.lang.ref.WeakReference
import javax.inject.Inject
import javax.inject.Singleton

/**
 * Releases active Media3/ExoPlayer file descriptors and queue entries for media items
 * that are about to be deleted from device storage.
 *
 * On FUSE-backed Android storage and several OEM kernels, holding an open file descriptor
 * on the active song/video while MediaProvider or SAF unlinks it can either block deletion
 * or leave the playback session referencing an orphaned URI.
 */
@Singleton
class ActivePlaybackDeletionBridge @Inject constructor() {

    @Volatile
    private var sessionPlayerRef: WeakReference<Player>? = null

    @Volatile
    private var localPlayerRef: WeakReference<Player>? = null

    fun attach(sessionPlayer: Player, localPlayer: Player?) {
        sessionPlayerRef = WeakReference(sessionPlayer)
        localPlayerRef = localPlayer?.let(::WeakReference)
    }

    fun detach(sessionPlayer: Player?) {
        val current = sessionPlayerRef?.get()
        if (sessionPlayer == null || current === sessionPlayer) {
            sessionPlayerRef = null
            localPlayerRef = null
        }
    }

    suspend fun releaseBeforeDelete(
        targetUris: Set<Uri>,
        targetMediaIds: Set<String>
    ) {
        if (targetUris.isEmpty() && targetMediaIds.isEmpty()) return
        if (sessionPlayerRef?.get() == null && localPlayerRef?.get() == null) return
        val uriStrings = targetUris.mapTo(HashSet()) { it.toString() }
        val mediaStoreKeys = buildSet {
            targetUris.forEach { uri -> extractCanonicalMediaStoreKey(uri)?.let(::add) }
            targetMediaIds.forEach { raw ->
                runCatching { Uri.parse(raw) }.getOrNull()?.let { uri ->
                    extractCanonicalMediaStoreKey(uri)?.let(::add)
                }
            }
        }

        withContext(Dispatchers.Main.immediate) {
            sessionPlayerRef?.get()?.let { player ->
                releaseMatchingFromPlayer(player, uriStrings, targetMediaIds, mediaStoreKeys)
            }
            val local = localPlayerRef?.get()
            if (local != null && local !== sessionPlayerRef?.get()) {
                releaseMatchingFromPlayer(local, uriStrings, targetMediaIds, mediaStoreKeys)
            }
        }
    }

    private fun releaseMatchingFromPlayer(
        player: Player,
        uriStrings: Set<String>,
        mediaIds: Set<String>,
        mediaStoreKeys: Set<String>
    ) {
        val count = player.mediaItemCount
        if (count <= 0) return

        val matchingIndices = ArrayList<Int>()
        for (index in 0 until count) {
            val item = player.getMediaItemAt(index)
            val itemId = item.mediaId
            val itemUri = item.localConfiguration?.uri
            val itemUriString = itemUri?.toString()
            val itemCanonicalKey = itemUri?.let(::extractCanonicalMediaStoreKey)
                ?: runCatching { Uri.parse(itemId) }.getOrNull()?.let(::extractCanonicalMediaStoreKey)
            val matches = itemId in mediaIds ||
                itemId in uriStrings ||
                (itemUriString != null && itemUriString in uriStrings) ||
                (itemCanonicalKey != null && itemCanonicalKey in mediaStoreKeys)
            if (matches) {
                matchingIndices.add(index)
            }
        }
        if (matchingIndices.isEmpty()) return

        if (matchingIndices.size >= count) {
            runCatching {
                player.stop()
                player.clearMediaItems()
            }
        } else {
            val currentRemoved = player.currentMediaItemIndex in matchingIndices
            if (currentRemoved) {
                runCatching { player.pause() }
            }
            for (index in matchingIndices.asReversed()) {
                runCatching { player.removeMediaItem(index) }
            }
        }
    }

    companion object {
        /**
         * Normalizes `content://media/<any_volume>/{video|audio}/media/<id>` to `<type>:<id>`
         * so volume-specific and `external` synthetic URIs match the same queue item.
         */
        internal fun extractCanonicalMediaStoreKey(uri: Uri): String? {
            if (!uri.scheme.equals("content", ignoreCase = true)) return null
            if (!uri.authority.equals("media", ignoreCase = true)) return null
            val segments = uri.pathSegments
            if (segments.size < 4) return null
            val kind = segments[1].lowercase()
            val table = segments[2].lowercase()
            val id = segments[3].toLongOrNull() ?: return null
            if (table != "media" || (kind != "video" && kind != "audio" && kind != "images")) {
                return null
            }
            return "$kind:$id"
        }
    }
}
