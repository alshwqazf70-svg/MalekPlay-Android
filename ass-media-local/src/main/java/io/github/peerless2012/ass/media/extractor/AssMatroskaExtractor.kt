package io.github.peerless2012.ass.media.extractor

import android.util.Log
import androidx.annotation.OptIn
import androidx.media3.common.util.ParsableByteArray
import androidx.media3.common.util.UnstableApi
import androidx.media3.extractor.ExtractorInput
import androidx.media3.extractor.ExtractorOutput
import androidx.media3.extractor.mkv.EbmlProcessor
import androidx.media3.extractor.mkv.MatroskaExtractor
import androidx.media3.extractor.text.SubtitleParser
import io.github.peerless2012.ass.media.AssHandler
import io.github.peerless2012.ass.media.text.AssSubtitleExtractorOutput
import io.github.peerless2012.ass.media.type.AssRenderType

@OptIn(UnstableApi::class)
class AssMatroskaExtractor(
    subtitleParserFactory: SubtitleParser.Factory,
    private val assHandler: AssHandler
) : MatroskaExtractor(subtitleParserFactory) {

    private var currentAttachmentName: String? = null
    private var currentAttachmentMime: String? = null

    /** Nullable when a future Media3 release renames the internal field. */
    internal val subtitleSample: ParsableByteArray? by lazy {
        runCatching { subtitleSampleField?.get(this) as? ParsableByteArray }
            .onFailure { Log.w(TAG, "Could not access Media3 subtitleSample", it) }
            .getOrNull()
    }

    override fun getElementType(id: Int): Int {
        return when (id) {
            ID_ATTACHMENTS -> EbmlProcessor.ELEMENT_TYPE_MASTER
            ID_ATTACHED_FILE -> EbmlProcessor.ELEMENT_TYPE_MASTER
            ID_FILE_NAME -> EbmlProcessor.ELEMENT_TYPE_STRING
            ID_FILE_MIME_TYPE -> EbmlProcessor.ELEMENT_TYPE_STRING
            ID_FILE_DATA -> EbmlProcessor.ELEMENT_TYPE_BINARY
            else -> super.getElementType(id)
        }
    }

    override fun isLevel1Element(id: Int): Boolean {
        return super.isLevel1Element(id) || id == ID_ATTACHMENTS
    }

    override fun startMasterElement(id: Int, contentPosition: Long, contentSize: Long) {
        when (id) {
            ID_EBML -> {
                if (assHandler.renderType != AssRenderType.CUES) {
                    val field = extractorOutputField
                    val currentExtractor = field?.let {
                        runCatching { it.get(this) as? ExtractorOutput }.getOrNull()
                    }
                    if (field != null && currentExtractor != null &&
                        currentExtractor !is AssSubtitleExtractorOutput
                    ) {
                        runCatching {
                            field.set(
                                this,
                                AssSubtitleExtractorOutput(currentExtractor, assHandler, this)
                            )
                        }.onFailure {
                            Log.w(TAG, "Could not wrap Media3 extractor output", it)
                        }
                    }
                }
                super.startMasterElement(id, contentPosition, contentSize)
            }
            ID_ATTACHED_FILE -> clearAttachment()
            else -> super.startMasterElement(id, contentPosition, contentSize)
        }
    }

    override fun endMasterElement(id: Int) {
        when (id) {
            ID_VIDEO -> {
                // We need to get the video dimensions very early
                val track = getCurrentTrack(id)
                assHandler.setVideoSize(track.width, track.height)
                super.endMasterElement(id)
            }
            ID_ATTACHED_FILE -> clearAttachment()
            else -> super.endMasterElement(id)
        }
    }

    override fun stringElement(id: Int, value: String) {
        when (id) {
            ID_FILE_NAME -> currentAttachmentName = value
            ID_FILE_MIME_TYPE -> currentAttachmentMime = value
            else -> super.stringElement(id, value)
        }
    }

    override fun binaryElement(id: Int, contentSize: Int, input: ExtractorInput) {
        when (id) {
            ID_FILE_DATA -> {
                val attachmentName = currentAttachmentName
                val attachmentMime = currentAttachmentMime
                if (attachmentName.isNullOrBlank() || attachmentMime.isNullOrBlank()) {
                    input.skipFully(contentSize)
                    return
                }

                // Attachment size comes from an untrusted MKV header: reject
                // negative or oversized values before allocating (OOM / negative
                // array size on a crafted file).
                if (attachmentMime in fontMimeTypes && contentSize in 1..MAX_FONT_BYTES) {
                    val data = ByteArray(contentSize)
                    input.readFully(data, 0, contentSize)
                    assHandler.addFont(attachmentName, data)
                } else {
                    input.skipFully(contentSize)
                }
            }
            else -> super.binaryElement(id, contentSize, input)
        }
    }

    private fun clearAttachment() {
        currentAttachmentName = null
        currentAttachmentMime = null
    }

    companion object {
        private const val TAG = "AssMatroskaExtractor"
        const val MAX_FONT_BYTES = 16 * 1024 * 1024
        const val ID_EBML = 0x1A45DFA3
        const val ID_VIDEO = 0xE0
        const val ID_ATTACHMENTS = 0x1941A469
        const val ID_ATTACHED_FILE = 0x61A7
        const val ID_FILE_NAME = 0x466E
        const val ID_FILE_MIME_TYPE = 0x4660
        const val ID_FILE_DATA = 0x465C

        val fontMimeTypes = listOf(
            "font/ttf",
            "font/otf",
            "font/sfnt",
            "font/woff",
            "font/woff2",
            "application/font-sfnt",
            "application/font-woff",
            "application/x-truetype-font",
            "application/vnd.ms-opentype",
            "application/x-font-ttf",
        )

        // Lazy, failure-tolerant reflection: a Media3 rename must not take down
        // the whole extractor class with ExceptionInInitializerError.
        private fun internalField(name: String) = runCatching {
            MatroskaExtractor::class.java.getDeclaredField(name).apply { isAccessible = true }
        }.onFailure { Log.w(TAG, "Media3 internal field unavailable: $name", it) }.getOrNull()

        val extractorOutputField = internalField("extractorOutput")
        val subtitleSampleField = internalField("subtitleSample")
    }
}
