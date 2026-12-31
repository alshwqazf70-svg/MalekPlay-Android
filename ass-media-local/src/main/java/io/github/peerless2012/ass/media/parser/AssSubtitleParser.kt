package io.github.peerless2012.ass.media.parser

import androidx.media3.common.Format
import androidx.media3.common.text.Cue
import androidx.media3.common.util.Consumer
import androidx.media3.common.util.UnstableApi
import androidx.media3.extractor.text.CuesWithTiming
import androidx.media3.extractor.text.SubtitleParser
import io.github.peerless2012.ass.AssTexType
import io.github.peerless2012.ass.media.AssHandler
import io.github.peerless2012.ass.AssTrack
import io.github.peerless2012.ass.media.type.AssRenderType

@UnstableApi
abstract class AssSubtitleParser(
    protected val assHandler: AssHandler,
    protected val track: AssTrack,
    private val segment: Boolean
): SubtitleParser {

    private val fadPattern = """\\fad\((\d+),(\d+)\)""".toRegex()

    final override fun parse(
        data: ByteArray,
        offset: Int,
        length: Int,
        outputOptions: SubtitleParser.OutputOptions,
        output: Consumer<CuesWithTiming>
    ) {
        onParse(data, offset, length)
        if (assHandler.renderType != AssRenderType.CUES) {
            return
        }
        val events = assHandler.render?.let { currentRender ->
            assHandler.nativeRenderAccess.withRender(currentRender) { track.getEvents() }
        }
        events?.forEach {event ->

            // Note
            // When use fade effect, the default start time will display nothing.
            // So we find the fade in and out time, pass the content real display time to ass.
            // And we also change the start time and duration.
            val fadeMatch = fadPattern.find(event.text)
            var fadeIn = 0
            var fadeOut = 0
            fadeMatch?.destructured?.let { (newFadeIn, newFadeOut) ->
                // Malformed or huge \fad values (or non-numeric fields) used to
                // throw NumberFormatException and abort subtitle parsing. Clamp
                // each field and keep the fade window inside the event duration
                // so cues never get a negative duration.
                val durationMs = event.duration.toLong().coerceAtLeast(0L)
                fadeIn = (newFadeIn.trim().toIntOrNull() ?: 0).toLong()
                    .coerceIn(0L, durationMs / 2L).toInt()
                fadeOut = (newFadeOut.trim().toIntOrNull() ?: 0).toLong()
                    .coerceIn(0L, (durationMs - fadeIn).coerceAtLeast(0L)).toInt()
            }

            val cues = mutableListOf<Cue>()
            val videoWidth = assHandler.videoSize.width
            val videoHeight = assHandler.videoSize.height
            if (videoWidth <= 0 || videoHeight <= 0) return@forEach
            val frames = assHandler.render?.let { currentRender ->
                assHandler.nativeRenderAccess.renderFrame(
                    currentRender,
                    event.start + fadeIn,
                    AssTexType.BITMAP_RGBA
                )
            }
            frames?.images?.let { texts ->
                texts.forEach { tex ->
                    tex.bitmap?.let { bitmap ->
                        val cue = Cue.Builder()
                            .setBitmap(bitmap)
                            .setZIndex(event.layer)
                            .setPosition((tex.x / videoWidth.toFloat()).coerceIn(0f, 1f))
                            .setPositionAnchor(Cue.ANCHOR_TYPE_START)
                            .setLine((tex.y / videoHeight.toFloat()).coerceIn(0f, 1f), Cue.LINE_TYPE_FRACTION)
                            .setLineAnchor(Cue.ANCHOR_TYPE_START)
                            .setSize((bitmap.width / videoWidth.toFloat()).coerceIn(0f, 1f))
                            .setBitmapHeight((bitmap.height / videoHeight.toFloat()).coerceIn(0f, 1f))
                            .build()
                        cues.add(cue)
                    }
                }
                val cwt = CuesWithTiming(
                    cues,
                    (event.start + fadeIn) * 1000L,
                    ((event.duration - fadeIn - fadeOut).toLong() * 1000L).coerceAtLeast(0L)
                )
                output.accept(cwt)
            }
        }
        if (segment) {
            assHandler.render?.let { currentRender ->
                assHandler.nativeRenderAccess.withRender(currentRender) { track.clearEvent() }
            }
        }
    }

    abstract fun onParse(data: ByteArray, offset: Int, length: Int)

    final override fun getCueReplacementBehavior(): Int {
        return Format.CUE_REPLACEMENT_BEHAVIOR_REPLACE
    }

}