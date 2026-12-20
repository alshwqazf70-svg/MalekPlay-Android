package com.malekplay.ui.player

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch

/** Main-thread owner for work whose callbacks must never outlive a media request. */
internal class MediaScopedJob(
    private val scope: CoroutineScope,
    private val currentMediaId: () -> String?
) {
    private var job: Job? = null
    private var generation = 0L

    fun cancel() {
        generation++
        job?.cancel()
        job = null
    }

    fun launch(
        mediaId: String,
        onStart: () -> Unit,
        onFailure: (Throwable) -> Unit,
        onFinish: () -> Unit,
        work: suspend (isCurrent: () -> Boolean) -> Unit
    ): Job {
        cancel()
        val requestId = generation
        val isCurrent = { generation == requestId && currentMediaId() == mediaId }
        val next = scope.launch(start = CoroutineStart.LAZY) {
            if (!isCurrent()) return@launch
            onStart()
            try {
                work(isCurrent)
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (error: Throwable) {
                if (isCurrent()) onFailure(error)
            } finally {
                if (isCurrent()) {
                    onFinish()
                    job = null
                }
            }
        }
        job = next
        next.start()
        return next
    }
}
