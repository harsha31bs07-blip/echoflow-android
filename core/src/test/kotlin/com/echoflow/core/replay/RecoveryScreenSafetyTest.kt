package com.echoflow.core.replay

import com.echoflow.core.flow.ElementDescriptor
import com.echoflow.core.flow.Flow
import com.echoflow.core.flow.Step
import com.echoflow.core.gateway.ActionOutcome
import com.echoflow.core.gateway.GateContext
import com.echoflow.core.gateway.PlannedAction
import com.echoflow.core.model.CaptureDiagnostics
import com.echoflow.core.model.ScreenSnapshot
import com.echoflow.core.safety.SafetyGuard
import com.echoflow.core.testing.screen
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.test.runTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertTrue

internal class RecoveryScreenSafetyTest {
    private val pkg = "com.example.notes"
    private val safe = screen(pkg) { text("Browse notes"); button("Continue browsing") }
    private val flow = Flow(
        id = "notes", name = "Browse notes", appPackage = pkg, template = "browse notes",
        examples = emptyList(), slots = emptyList(),
        steps = listOf(Step.TypeText(ElementDescriptor(viewId = "$pkg:id/missing", className = "android.widget.EditText"), literal = "synthetic query")),
    )

    @Test fun `truncated captures never request recovery`() = runTest {
        assertNoAdvice(safe.copy(diagnostics = CaptureDiagnostics(2, 2, truncated = true)))
    }

    @Test fun `withheld children never request recovery`() = runTest {
        assertNoAdvice(safe.copy(diagnostics = CaptureDiagnostics(2, 2, withheldChildren = 1)))
    }

    @Test fun `cart headings without commit buttons never request recovery`() = runTest {
        for (heading in listOf("Your cart", "Your cart (2 items)", "Shopping basket", "My shopping bag", "Review checkout")) {
            assertNoAdvice(screen(pkg) { text(heading); text("Synthetic item") })
        }
    }

    @Test fun `sensitive unreadable and missing package screens never request recovery`() = runTest {
        for (snapshot in listOf(
            screen(pkg) { text("Choose payment method") },
            screen(pkg) { text("Welcome"); edit(password = true) },
            screen(pkg) { text("Enter OTP"); edit(hint = "OTP") },
            screen(pkg) { text("Sign in"); edit(hint = "Email address") },
            screen(pkg) { text("Place order") },
            screen(pkg) {}, safe.copy(packageName = null), safe.copy(packageName = ""),
        )) assertNoAdvice(snapshot)
    }

    @Test fun `readable loading screen never requests recovery`() = runTest {
        assertNoAdvice(screen(pkg) { text("Loading notes"); node("android.widget.ProgressBar") })
    }

    @Test fun `failed fresh capture does not reuse cached safe content`() = runTest {
        val host = TestHost(safe).apply { fresh = null }
        run(host)
        assertEquals(0, host.adviceCalls)
        assertTrue(host.captureCalls > 0)
    }

    @Test fun `fresh unsafe capture blocks advice despite a cached safe screen`() = runTest {
        val host = TestHost(safe).apply { fresh = screen(pkg) { text("Your cart") } }
        run(host)
        assertEquals(0, host.adviceCalls)
        assertTrue(host.captureCalls > 0)
    }

    @Test fun `changed safe capture discards stale recovery context`() = runTest {
        val host = TestHost(safe).apply { fresh = screen(pkg) { text("Different notes page") } }
        run(host) { request ->
            assertTrue(request.screen.none { it.label == "Browse notes" })
            null
        }
        assertTrue(host.captureCalls > 0)
    }

    @Test fun `late advice on an unsafe fresh screen cannot act or ask`() = runTest {
        val replies = listOf(
            RecoveryAdvice.Back("synthetic"), RecoveryAdvice.Scroll("synthetic"),
            RecoveryAdvice.Dismiss(1, "synthetic"), RecoveryAdvice.Target(1, 0.9, "synthetic"),
            RecoveryAdvice.Ask("Which note should I choose?", "synthetic"), RecoveryAdvice.Wait("synthetic"),
        )
        val unsafe = listOf(
            screen(pkg) { text("Your cart") }, screen(pkg) { text("Welcome"); edit(password = true) },
            screen(pkg) { text("Choose payment method") }, screen(pkg) { text("Enter OTP"); edit(hint = "OTP") },
            screen(pkg) { text("Sign in"); edit(hint = "Email address") }, screen(pkg) { text("Place order") },
            screen(pkg) {}, safe.copy(packageName = null),
            screen(pkg) { text("Loading notes"); node("android.widget.ProgressBar") },
            safe.copy(diagnostics = CaptureDiagnostics(2, 2, truncated = true)),
            safe.copy(diagnostics = CaptureDiagnostics(2, 2, withheldChildren = 1)), null,
        )
        for (snapshot in unsafe) for (reply in replies) {
            val host = TestHost(safe)
            run(host) { host.fresh = snapshot; reply }
            assertEquals(1, host.adviceCalls)
            assertTrue(host.actions.isEmpty(), reply.toString())
            assertEquals(0, host.questions)
        }
    }

    @Test fun `late advice for a changed safe screen is ignored`() = runTest {
        val host = TestHost(safe)
        run(host) { request ->
            if (host.adviceCalls == 1) {
                host.fresh = screen(pkg) { text("Different notes page") }
                RecoveryAdvice.Back("synthetic")
            } else {
                assertTrue(request.screen.none { it.label == "Browse notes" })
                null
            }
        }
        assertTrue(host.actions.isEmpty())
    }

    @Test fun `guard trip during advice blocks the reply even on readable content`() = runTest {
        val host = TestHost(safe)
        run(host) {
            host.guard.onSnapshot(screen(pkg) { edit(password = true) })
            RecoveryAdvice.Back("synthetic")
        }
        assertEquals(1, host.adviceCalls)
        assertTrue(host.actions.isEmpty())
    }

    @Test fun `unchanged safe fresh screen allows advice with new capture ids`() = runTest {
        val host = TestHost(safe)
        run(host) { RecoveryAdvice.Back("synthetic") }
        assertEquals(1, host.adviceCalls)
        assertEquals(listOf<PlannedAction>(PlannedAction.Back), host.actions)
        assertEquals(2, host.captureCalls)
    }

    @Test fun `fresh capture cancellation propagates without requesting advice`() = runTest {
        val host = TestHost(safe).apply { cancelCapture = true }
        assertFailsWith<CancellationException> { run(host) }
        assertEquals(0, host.adviceCalls)
    }

    private suspend fun assertNoAdvice(snapshot: ScreenSnapshot) {
        val host = TestHost(snapshot)
        run(host)
        assertEquals(0, host.adviceCalls, snapshot.packageName)
    }

    private suspend fun run(host: TestHost, reply: (RecoveryRequest) -> RecoveryAdvice? = { null }) {
        val advisor = RecoveryAdvisor { request -> host.adviceCalls++; reply(request) }
        ReplayEngine(host, host.guard, stepBudgetMs = 12_000, advisor = advisor, popupRules = false).run(flow, emptyMap())
    }

    private class TestHost(private var cached: ScreenSnapshot) : ReplayHost {
        val guard = SafetyGuard()
        var fresh: ScreenSnapshot? = cached
        var cancelCapture = false
        var captureCalls = 0
        var adviceCalls = 0
        var questions = 0
        val actions = mutableListOf<PlannedAction>()
        private var clock = 0L
        private var nextId = 10L

        override fun current() = cached
        override suspend fun captureForAi(): ScreenSnapshot? {
            captureCalls++
            if (cancelCapture) throw CancellationException("synthetic cancellation")
            return fresh?.copy(id = nextId++)?.also { cached = it }
        }
        override fun nowMs() = clock.also { clock += 200 }
        override suspend fun awaitSettled(afterId: Long, timeoutMs: Long) = cached.also { clock += 700 }
        override suspend fun perform(action: PlannedAction, context: GateContext): ActionOutcome {
            actions += action
            cached = screen(cached.packageName.orEmpty()) { text("Welcome"); edit(password = true) }
            fresh = cached
            return ActionOutcome.Performed(cached, guard.onSnapshot(cached))
        }
        override suspend fun ask(question: String, choices: List<String>): String? { questions++; return null }
        override fun say(text: String) = Unit
    }
}
