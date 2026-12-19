package com.malekplay.player

import android.os.Handler
import android.os.Looper

/** Main-thread owner of at most one recovery callback, including service teardown. */
internal class PendingGpuRecovery {
    private val handler = Handler(Looper.getMainLooper())
    private var pending: Runnable? = null
    private var closed = false

    fun replace(recover: () -> Unit) {
        check(Looper.myLooper() == handler.looper)
        cancel()
        if (closed) return
        val task = Runnable {
            pending = null
            if (!closed) recover()
        }
        pending = task
        handler.post(task)
    }

    fun cancel() {
        check(Looper.myLooper() == handler.looper)
        pending?.let(handler::removeCallbacks)
        pending = null
    }

    fun close() {
        cancel()
        closed = true
    }
}
