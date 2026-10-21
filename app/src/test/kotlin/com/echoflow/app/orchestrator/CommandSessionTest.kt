package com.echoflow.app.orchestrator

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.withContext
import org.junit.jupiter.api.Test
import kotlin.coroutines.Continuation
import kotlin.coroutines.resume
import kotlin.coroutines.suspendCoroutine
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

@OptIn(ExperimentalCoroutinesApi::class)
internal class CommandSessionTest {
    @Test fun `stop cancels every command stage and prevents continuation`() = runTest {
        for (stage in listOf("matching", "confirmation", "intro speech", "replay", "result speech")) {
            val session = CommandSession()
            val release = CompletableDeferred<Unit>()
            var entered = false
            var continued = false
            var cancelled = false
            assertTrue(session.start(backgroundScope) {
                try {
                    entered = true
                    release.await()
                    it.ensureCurrent()
                    continued = true
                } finally { cancelled = true }
            })
            runCurrent()
            assertTrue(entered, stage)
            assertTrue(session.cancel(), stage)
            release.complete(Unit)
            runCurrent()
            assertTrue(cancelled, stage)
            assertFalse(continued, stage)
            assertFalse(session.isBusy, stage)
        }
    }

    @Test fun `a second command cannot enter while the first is matching or speaking`() = runTest {
        val session = CommandSession()
        var starts = 0
        assertTrue(session.start(backgroundScope) { starts++; awaitCancellation() })
        assertFalse(session.start(backgroundScope) { starts++ })
        runCurrent()
        assertEquals(1, starts)
        assertFalse(session.start(backgroundScope) { starts++ })
        assertTrue(session.cancel())
    }

    @Test fun `stop before dispatch prevents a queued command from starting`() = runTest {
        val session = CommandSession()
        var starts = 0
        assertTrue(session.start(backgroundScope) { starts++ })
        assertTrue(session.cancel())
        runCurrent()
        assertEquals(0, starts)
        assertTrue(session.start(backgroundScope) { starts++ })
        runCurrent()
        assertEquals(1, starts)
        assertFalse(session.isBusy)
    }

    @Test fun `late cancelled cleanup saves its record without changing a newer command`() = runTest {
        val session = CommandSession()
        val releaseCleanup = CompletableDeferred<Unit>()
        var old: CommandSession.Operation? = null
        var newest: CommandSession.Operation? = null
        var state = "idle"
        var saved = 0
        var spoken = 0
        session.start(backgroundScope) { operation ->
            old = operation
            try { awaitCancellation() } finally {
                withContext(NonCancellable) {
                    releaseCleanup.await()
                    saved++
                    operation.update { state = "old result"; spoken++ }
                }
            }
        }
        runCurrent()
        session.cancel()
        runCurrent()
        session.start(backgroundScope) { operation ->
            newest = operation
            operation.update { state = "new command" }
            awaitCancellation()
        }
        runCurrent()
        releaseCleanup.complete(Unit)
        runCurrent()
        assertEquals(1, saved)
        assertEquals(0, spoken)
        assertEquals("new command", state)
        assertTrue(session.isBusy)
        assertFalse(assertNotNull(old).isCurrent)
        assertTrue(assertNotNull(newest).isCurrent)
        assertTrue(newest!!.id > old!!.id)
    }

    @Test fun `late noncooperative reply cannot act after stop and restart`() = runTest {
        val session = CommandSession()
        var pending: Continuation<Unit>? = null
        var actions = 0
        session.start(backgroundScope) { operation ->
            suspendCoroutine<Unit> { pending = it }
            operation.ensureCurrent()
            actions++
        }
        runCurrent()
        session.cancel()
        session.start(backgroundScope) { awaitCancellation() }
        runCurrent()
        assertNotNull(pending).resume(Unit)
        runCurrent()
        assertEquals(0, actions)
        assertTrue(session.isBusy)
    }

    @Test fun `question speech is a child and is cancelled with its command`() = runTest {
        val session = CommandSession()
        var speaking = false
        session.start(backgroundScope) { operation ->
            assertEquals(operation, currentCoroutineContext()[CommandSession.Operation])
            coroutineScope {
                launch {
                    speaking = true
                    try { awaitCancellation() } finally { speaking = false }
                }
                awaitCancellation()
            }
        }
        runCurrent()
        assertTrue(speaking)
        session.cancel()
        runCurrent()
        assertFalse(speaking)
    }

    @Test fun `normal completion releases the command for the next one`() = runTest {
        val session = CommandSession()
        var updates = 0
        session.start(backgroundScope) { assertTrue(it.update { updates++ }) }
        runCurrent()
        assertFalse(session.isBusy)
        assertFalse(session.cancel())
        assertTrue(session.start(backgroundScope) { updates++ })
        runCurrent()
        assertEquals(2, updates)
    }

    @Test fun `cancelled question cleanup cannot clear a newer answer owner`() = runTest {
        val session = CommandSession()
        var answerOwner: Long? = null
        val release = CompletableDeferred<Unit>()
        session.start(backgroundScope) { operation ->
            operation.update { answerOwner = operation.id }
            try { awaitCancellation() } finally {
                withContext(NonCancellable) {
                    release.await()
                    operation.update { answerOwner = null }
                }
            }
        }
        runCurrent()
        session.cancel()
        session.start(backgroundScope) { operation ->
            operation.update { answerOwner = operation.id }
            awaitCancellation()
        }
        runCurrent()
        val newest = answerOwner
        release.complete(Unit)
        runCurrent()
        assertEquals(newest, answerOwner)
        assertNotNull(answerOwner)
    }
}
