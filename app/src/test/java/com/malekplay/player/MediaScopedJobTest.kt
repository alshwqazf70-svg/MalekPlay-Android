package com.malekplay.player

import com.malekplay.ui.player.MediaScopedJob
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import org.junit.Assert.*
import org.junit.Test

class MediaScopedJobTest {
    @Test fun staleSuccessCannotAttachOrClearNewDownload() = staleCompletion(false)
    @Test fun staleFailureCannotSetErrorOrClearNewDownload() = staleCompletion(true)

    private fun staleCompletion(fail: Boolean) = runBlocking {
        // Undispatched execution plus explicit gates: no sleeps, threads or timing guesses.
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Unconfined)
        var media: String? = "A"
        val owner = MediaScopedJob(scope) { media }
        val a = CompletableDeferred<Unit>()
        val b = CompletableDeferred<Unit>()
        var loading = false
        var error: String? = null
        val attached = mutableListOf<String>()
        fun start(id: String, gate: CompletableDeferred<Unit>) = owner.launch(
            id,
            onStart = { loading = true; error = null },
            onFailure = { error = id },
            onFinish = { loading = false }
        ) { isCurrent ->
            // Model a provider that completes or throws even after cancellation.
            withContext(NonCancellable) { gate.await() }
            if (id == "A" && fail) throw IllegalStateException("provider failure")
            if (isCurrent()) attached += id
        }
        try {
            val first = start("A", a)
            owner.cancel()
            media = "B"
            val second = start("B", b)
            a.complete(Unit)
            first.join()
            assertTrue(loading)
            assertNull(error)
            assertTrue(attached.isEmpty())
            assertTrue(second.isActive)
            b.complete(Unit)
            second.join()
            assertEquals(listOf("B"), attached)
            assertFalse(loading)
            assertNull(error)
        } finally {
            scope.cancel()
        }
    }

    @Test fun nullMediaInvalidatesOldCallbacks() = runBlocking {
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Unconfined)
        var media: String? = "A"
        val owner = MediaScopedJob(scope) { media }
        val gate = CompletableDeferred<Unit>()
        var callbacks = 0
        val first = owner.launch("A", {}, { callbacks++ }, { callbacks++ }) { current ->
            withContext(NonCancellable) { gate.await() }
            if (current()) callbacks++
        }
        media = null
        gate.complete(Unit)
        first.join()
        assertEquals(0, callbacks)
        media = "A"
        val second = owner.launch("A", {}, { callbacks++ }, { callbacks++ }) { }
        second.join()
        assertEquals(1, callbacks)
        scope.cancel()
    }

    @Test fun sameMediaReplacementInvalidatesThePreviousGeneration() = runBlocking {
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Unconfined)
        val owner = MediaScopedJob(scope) { "A" }
        val gate = CompletableDeferred<Unit>()
        var finished = 0
        val first = owner.launch("A", {}, { finished++ }, { finished++ }) { current ->
            withContext(NonCancellable) { gate.await() }
            if (current()) finished++
        }
        val second = owner.launch("A", {}, { finished++ }, { finished++ }) { }
        second.join()
        gate.complete(Unit)
        first.join()
        assertEquals(1, finished)
        scope.cancel()
    }
}
