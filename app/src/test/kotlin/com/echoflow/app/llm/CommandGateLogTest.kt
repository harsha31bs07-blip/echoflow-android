package com.echoflow.app.llm

import com.echoflow.app.BuildConfig
import com.echoflow.app.orchestrator.MainActivityCommandEntry
import com.echoflow.core.flow.Flow
import com.echoflow.core.model.ScreenSnapshot
import com.echoflow.core.model.UiElement
import com.echoflow.core.nlu.IntentMatcher
import com.echoflow.core.safety.AiScreenPolicy.Decision
import com.echoflow.core.safety.SafetyGuard
import kotlinx.coroutines.test.runTest
import org.junit.jupiter.api.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull
import kotlin.test.assertTrue

internal class CommandGateLogTest {
    private val fixedMessages = setOf(
        "command gate: ALLOWED", "command gate: NO_CAPTURE", "command gate: NO_PACKAGE",
        "command gate: GUARD_TRIPPED", "command gate: TRUNCATED", "command gate: WITHHELD_CHILDREN",
        "command gate: LOADING", "command gate: NO_LABELS", "command gate: CART_HEADING",
        "command gate: SENSITIVE_PASSWORD", "command gate: SENSITIVE_OTP", "command gate: SENSITIVE_PAYMENT",
        "command gate: SENSITIVE_LOGIN", "command gate: CHECKOUT", "command gate: OPAQUE_UNKNOWN",
    )

    @Test fun `debug logs contain only fixed messages and the fixed tag`() {
        val lines = mutableListOf<Pair<String, String>>()
        for (decision in Decision.entries) CommandGateLog.write(decision, true) { tag, message -> lines += tag to message }
        assertEquals(fixedMessages, lines.map { it.second }.toSet())
        assertEquals(fixedMessages.size, lines.size)
        assertEquals(setOf("EchoGate"), lines.map { it.first }.toSet())
    }

    @Test fun `release logging emits nothing for any decision`() {
        for (decision in Decision.entries) CommandGateLog.write(decision, false) { _, _ ->
            error("Release must not emit gate diagnostics")
        }
    }

    @Test fun `current variant obeys the build debug flag`() {
        val lines = mutableListOf<String>()
        CommandGateLog.write(Decision.ALLOWED, BuildConfig.DEBUG) { _, message -> lines += message }
        assertEquals(if (BuildConfig.DEBUG) listOf("command gate: ALLOWED") else emptyList(), lines)
    }

    @Test fun `main activity proof failures use a fixed denial code`() {
        val entry = MainActivityCommandEntry()
        assertEquals(Decision.NO_CAPTURE, CommandScreenSafety.evaluateCommand(null, SafetyGuard(), entry))
        assertEquals(Decision.ALLOWED, CommandScreenSafety.evaluateCommand(CommandScreenCapture.MainActivity, SafetyGuard(), entry))
        entry.invalidate()
        assertEquals(Decision.NO_CAPTURE, CommandScreenSafety.evaluateCommand(CommandScreenCapture.MainActivity, SafetyGuard(), entry))
    }

    @Test fun `screen and command content never reach gate logs when a reply is discarded`() = runTest {
        var snapshot = ScreenSnapshot(1, 0, "private.fixture.package", elements = listOf(
            UiElement(0, text = "Browse PRIVATE_LABEL", viewId = "private.fixture:id/PRIVATE_VIEW"),
        ))
        val guard = SafetyGuard()
        val lines = mutableListOf<Pair<String, String>>()
        var requests = 0
        val matching = CommandMatching(IntentMatcher(), {
            val decision = CommandScreenSafety.evaluateCommand(CommandScreenCapture.External(snapshot), guard, null)
            CommandGateLog.write(decision, true) { tag, message -> lines += tag to message }
            decision == Decision.ALLOWED
        }) { _, _ ->
            requests++
            snapshot = snapshot.copy(elements = snapshot.elements + UiElement(1, editable = true, password = true, text = "PRIVATE_SLOT"))
            null
        }
        val flow = Flow("search", "Search music", "example.app", template = "search music", examples = listOf("search music"), slots = emptyList(), steps = emptyList())
        assertEquals(IntentMatcher().match("please find tunes PRIVATE_COMMAND", listOf(flow)), matching.match("please find tunes PRIVATE_COMMAND", listOf(flow)))
        assertEquals(1, requests)
        assertEquals(listOf("command gate: ALLOWED", "command gate: SENSITIVE_PASSWORD"), lines.map { it.second })
        assertTrue(lines.all { it.first == "EchoGate" && it.second in fixedMessages })
    }
}
