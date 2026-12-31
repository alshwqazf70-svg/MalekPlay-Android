package io.github.peerless2012.ass.media.executor

import io.github.peerless2012.ass.AssFrame
import io.github.peerless2012.ass.AssRender
import io.github.peerless2012.ass.AssTexType

/**
 * Shared gate for calls into native libass rendering.
 *
 * Renderers (executor, TextureView, parser, GL overlay) capture the [AssRender]
 * instance they were given, but the owning
 * [io.github.peerless2012.ass.media.AssHandler] may release that handle from
 * another thread on item transition or player release. This gate runs the
 * native call while holding the handler's render lock and verifies the captured
 * renderer is still the live one, so a stale caller gets null instead of
 * touching freed native memory.
 */
interface AssNativeRenderAccess {

    /**
     * Runs [block] against [render] only when it is still the live renderer.
     * Returns null when [render] has already been released or replaced.
     */
    fun <T> withRender(render: AssRender, block: (AssRender) -> T): T?

    fun renderFrame(render: AssRender, timeMs: Long, type: AssTexType): AssFrame? =
        withRender(render) { it.renderFrame(timeMs, type) }

    fun setFrameSize(render: AssRender, width: Int, height: Int) {
        if (width <= 0 || height <= 0) return
        withRender(render) { it.setFrameSize(width, height) }
    }
}
