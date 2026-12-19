package com.malekplay.player

import android.os.Bundle
import androidx.media3.session.SessionCommand
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch

data class SleepTimerState(val remainingMs: Long = 0, val endOfItem: Boolean = false) {
    val active: Boolean get() = endOfItem || remainingMs > 0
}

/** Private session protocol. Durations only; elapsed-realtime deadlines never enter the UI. */
object PlaybackSleepTimer {
    const val ACTION_SET = "com.malekplay.action.SET_SLEEP_TIMER"
    const val KEY_MINUTES = "sleep_minutes"
    const val KEY_END_OF_ITEM = "sleep_end_of_item"
    const val KEY_REMAINING_MS = "sleep_remaining_ms"
    val command get() = SessionCommand(ACTION_SET, Bundle.EMPTY)

    fun read(extras: Bundle) = SleepTimerState(
        extras.getLong(KEY_REMAINING_MS, 0L).coerceAtLeast(0L),
        extras.getBoolean(KEY_END_OF_ITEM, false)
    )
}

/** Confined to the service application looper, independent of any Activity/ViewModel. */
internal class ServiceSleepTimer(
    private val scope: CoroutineScope,
    private val elapsedRealtime: () -> Long,
    private val publish: (SleepTimerState) -> Unit,
    private val pause: () -> Unit
) {
    private var job: Job? = null
    private var generation = 0L
    private var endOfItem = false
    private var closed = false

    fun setMinutes(minutes: Int) {
        require(minutes in 1..240)
        if (closed) return
        cancel()
        val request = generation
        val deadline = elapsedRealtime() + minutes * 60_000L
        val next = scope.launch(start = CoroutineStart.LAZY) {
            while (request == generation) {
                val remaining = (deadline - elapsedRealtime()).coerceAtLeast(0L)
                if (remaining == 0L) {
                    job = null
                    publish(SleepTimerState())
                    pause()
                    break
                }
                publish(SleepTimerState(remainingMs = remaining))
                delay(minOf(remaining, 1_000L))
            }
        }
        job = next
        next.start()
    }

    fun setEndOfItem() {
        if (closed) return
        cancel()
        endOfItem = true
        publish(SleepTimerState(endOfItem = true))
    }

    fun onItemEnded() {
        if (!endOfItem || closed) return
        cancel()
        pause()
    }

    fun cancel() {
        generation++
        job?.cancel()
        job = null
        endOfItem = false
        publish(SleepTimerState())
    }

    fun close() {
        closed = true
        cancel()
    }
}
