package com.echoflow.app.llm

import com.echoflow.core.flow.Flow
import com.echoflow.core.model.CaptureDiagnostics
import com.echoflow.core.model.ScreenSnapshot
import com.echoflow.core.model.UiElement
import com.echoflow.core.nlu.IntentMatcher
import com.echoflow.core.nlu.LlmIntent
import com.echoflow.core.safety.SafetyGuard
import com.echoflow.core.safety.SensitiveKind
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.launch
import org.junit.jupiter.api.Test
import kotlin.test.assertFalse
import kotlin.test.assertEquals
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlin.coroutines.Continuation
import kotlin.coroutines.resume
import kotlin.coroutines.suspendCoroutine

@OptIn(ExperimentalCoroutinesApi::class)
internal class CommandScreenSafetyTest {
    private fun screen(vararg elements: UiElement) = ScreenSnapshot(1, 0, "example.app", elements = elements.toList())
    private fun label(text: String) = UiElement(0, text = text, className = "TextView", packageName = "example.app")
    private val safe = screen(label("Search products"))
    private val flow = Flow("pizza", "Order pizza", "example.app", template = "order pizza", examples = listOf("order pizza"), slots = emptyList(), steps = emptyList())

    @Test fun `sensitive checkout cart and unreadable screens keep matching local`() = runTest {
        val blocked = listOf(
            screen(label("Choose payment method")),
            screen(UiElement(0, editable = true, password = true)),
            screen(UiElement(0, editable = true, hintText = "OTP")),
            screen(label("Sign in"), UiElement(1, editable = true, hintText = "Email address")),
            screen(label("Place order")), screen(label("Your cart")), screen(label("Your cart (2 items)")),
            screen(label("My shopping bag")), screen(),
            screen(UiElement(0, className = "ProgressBar")),
            screen(label("Loading products"), UiElement(1, className = "ProgressBar")),
            safe.copy(packageName = null), safe.copy(diagnostics = CaptureDiagnostics(1, 1, truncated = true)),
            safe.copy(diagnostics = CaptureDiagnostics(1, 1, withheldChildren = 1)),
        )
        for (snapshot in blocked) {
            val guard = SafetyGuard()
            assertFalse(CommandScreenSafety.allows(snapshot, guard), guard.classify(snapshot).label)
            val matching = CommandMatching(IntentMatcher(), { CommandScreenSafety.allows(snapshot, guard) }) { _, _ ->
                error("Sensitive or unreadable screens must never call a provider")
            }
            assertEquals(IntentMatcher().match("order pizza", listOf(flow)), matching.match("order pizza", listOf(flow)))
            assertEquals(IntentMatcher().match("get a pizza", listOf(flow)), matching.match("get a pizza", listOf(flow)))
        }
        assertFalse(CommandScreenSafety.allows(null, SafetyGuard()))
    }

    @Test fun `guard requires explicit resume before matching on a safe screen`() {
        val guard = SafetyGuard()
        guard.onSnapshot(screen(UiElement(0, editable = true, password = true)))
        assertFalse(CommandScreenSafety.allows(safe, guard))
        guard.resume(safe, userConfirmed = true)
        assertTrue(CommandScreenSafety.allows(safe, guard))
    }

    @Test fun `every sensitive verdict is excluded`() {
        for (kind in SensitiveKind.entries) {
            assertFalse(CommandScreenSafety.allowsVerdict(com.echoflow.core.safety.ScreenVerdict(1, "example.app", setOf(kind), emptyList())))
        }
    }

    @Test fun `a screen becoming sensitive during the request discards the AI answer`() = runTest {
        var allowed = true
        val matching = CommandMatching(IntentMatcher(), { allowed }) { _, _ ->
            allowed = false
            LlmIntent("pizza", 0.9, emptyMap())
        }
        assertEquals(IntentMatcher().match("get a pizza", listOf(flow)), matching.match("get a pizza", listOf(flow)))
    }

    @Test fun `a provider returning after cancellation cannot publish candidates`() = runTest {
        var pending: Continuation<LlmIntent?>? = null
        var returned = false
        val matching = CommandMatching(IntentMatcher(), { true }) { _, _ ->
            suspendCoroutine { pending = it }
        }
        val job = launch {
            matching.match("get a pizza", listOf(flow))
            returned = true
        }
        runCurrent()
        assertTrue(pending != null)
        job.cancel()
        pending!!.resume(LlmIntent("pizza", 0.9, emptyMap()))
        runCurrent()
        assertTrue(job.isCancelled)
        assertFalse(returned)
    }

    @Test fun `a suspended screen check returning after stop cannot call AI or publish candidates`() = runTest {
        // An exact command never checks the screen (nothing leaves the phone); a loose one checks
        // before the AI call (1) and after it (2).
        for ((command, suspendedCheck, expectedRequests) in listOf(
            Triple("get a pizza", 1, 0), Triple("get a pizza", 2, 1),
        )) {
            var pending: Continuation<Boolean>? = null
            var checks = 0
            var requests = 0
            var returned = false
            val matching = CommandMatching(IntentMatcher(), {
                checks++
                if (checks == suspendedCheck) suspendCoroutine { pending = it } else true
            }) { _, _ ->
                requests++
                LlmIntent("pizza", 0.9, emptyMap())
            }
            val job = launch {
                matching.match(command, listOf(flow))
                returned = true
            }
            runCurrent()
            assertTrue(pending != null)
            job.cancel()
            pending!!.resume(true)
            runCurrent()
            assertFalse(returned, "screen check $suspendedCheck")
            assertEquals(expectedRequests, requests, "screen check $suspendedCheck")
        }
    }

    @Test fun `an exact command matches without a screen check or AI`() = runTest {
        var checks = 0
        val matching = CommandMatching(IntentMatcher(), { checks++; false }) { _, _ -> error("no AI for exact commands") }
        assertEquals("exact", matching.match("order pizza", listOf(flow)).first().source)
        assertEquals(0, checks)
    }
}
