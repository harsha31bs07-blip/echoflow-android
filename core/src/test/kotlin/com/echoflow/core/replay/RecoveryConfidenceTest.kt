package com.echoflow.core.replay

import com.echoflow.core.flow.ElementDescriptor
import com.echoflow.core.flow.Flow
import com.echoflow.core.flow.Step
import com.echoflow.core.gateway.ActionOutcome
import com.echoflow.core.gateway.GateContext
import com.echoflow.core.gateway.PlannedAction
import com.echoflow.core.model.ScreenSnapshot
import com.echoflow.core.runlog.RunStatus
import com.echoflow.core.safety.SafetyGuard
import com.echoflow.core.testing.screen
import kotlinx.coroutines.test.runTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull
import kotlin.test.assertTrue

internal class RecoveryConfidenceTest {
    private val pkg = "com.example.notes"
    private val target = ElementDescriptor(
        viewId = "$pkg:id/missing", text = "Original control", className = "android.widget.Button",
    )
    private val tap = Step.Tap(target)
    private val type = Step.TypeText(target.copy(text = null, className = "android.widget.EditText"), literal = "synthetic query")
    private val invalidConfidence = listOf(Double.NaN, Double.POSITIVE_INFINITY, Double.NEGATIVE_INFINITY, -0.01, 1.01, Double.MAX_VALUE)

    @Test fun `target confidence accepts finite JSON numbers including endpoints`() {
        for (literal in listOf("0", "-0.0", "0.75", "1", "7.5e-1", "1E0")) {
            assertEquals(RecoveryAdvice.Target(3, literal.toDouble(), ""), parse(literal), literal)
        }
    }

    @Test fun `target confidence rejects quoted numbers and special values`() {
        for (literal in listOf("0.9", "NaN", "Infinity", "-Infinity")) {
            assertNull(parse("\"" + literal + "\""), literal)
        }
    }

    @Test fun `target confidence rejects nonfinite and out of range numbers without clamping`() {
        for (literal in listOf("NaN", "Infinity", "-Infinity", "1e400", "-1e400", "-0.01", "1.01")) {
            assertNull(parse(literal), literal)
        }
    }

    @Test fun `target confidence rejects null booleans arrays and objects`() {
        for (literal in listOf("null", "true", "false", "[]", "{}")) {
            assertNull(parse(literal), literal)
        }
    }

    @Test fun `target confidence is required`() {
        assertNull(RecoveryPrompt.parse("""{"action":"target","id":3}""", setOf(3)))
    }

    @Test fun `target confidence rejects non JSON number syntax`() {
        for (literal in listOf("+0.9", ".9", "01", "1.", "0x1.8p-1", "0.9f")) {
            assertNull(parse(literal), literal)
        }
    }

    @Test fun `target advice rejects malformed JSON`() {
        for (reply in listOf(
            "{action:target,id:3,confidence:0.9}",
            """{"action":"target","id":3,"confidence":0.9,}""",
            """{"action":"target","id":3,"confidence":0.9} trailing""",
        )) assertNull(RecoveryPrompt.parse(reply, setOf(3)), reply)
    }

    @Test fun `invalid confidence from a direct advisor cannot tap`() = runTest {
        for (confidence in invalidConfidence) {
            val host = run(tap, confidence)
            assertTrue(host.adviceCalls > 0, confidence.toString())
            assertTrue(host.actions.isEmpty(), confidence.toString())
        }
    }

    @Test fun `invalid confidence from a direct advisor cannot type`() = runTest {
        for (confidence in invalidConfidence) {
            val host = run(type, confidence)
            assertTrue(host.adviceCalls > 0, confidence.toString())
            assertTrue(host.actions.isEmpty(), confidence.toString())
        }
    }

    @Test fun `finite confidence below the existing threshold cannot act`() = runTest {
        for (step in listOf(tap, type)) for (confidence in listOf(0.0, 0.749)) {
            val host = run(step, confidence)
            assertTrue(host.adviceCalls > 0)
            assertTrue(host.actions.isEmpty())
        }
    }

    @Test fun `valid confidence at the threshold and maximum can tap`() = runTest {
        for (confidence in listOf(0.75, 1.0)) {
            val host = run(tap, confidence)
            assertEquals(1, host.adviceCalls)
            assertEquals(1, host.actions.size)
            assertTrue(host.actions.single() is PlannedAction.Click)
            assertEquals(RunStatus.COMPLETED, host.result?.status)
        }
    }

    @Test fun `valid confidence at the threshold and maximum can type`() = runTest {
        for (confidence in listOf(0.75, 1.0)) {
            val host = run(type, confidence)
            assertEquals(1, host.adviceCalls)
            assertEquals(1, host.actions.size)
            val action = host.actions.single()
            assertTrue(action is PlannedAction.SetText)
            assertEquals("synthetic query", action.text)
            assertEquals(RunStatus.COMPLETED, host.result?.status)
        }
    }

    private fun parse(confidence: String) =
        RecoveryPrompt.parse("""{"action":"target","id":3,"confidence":$confidence}""", setOf(3))

    private suspend fun run(step: Step, confidence: Double): ConfidenceHost {
        val snapshot = screen(pkg) {
            text("Browse notes")
            if (step is Step.TypeText) {
                edit(hint = "First field", viewId = "$pkg:id/first")
                edit(hint = "Second field", viewId = "$pkg:id/second")
            } else button("Renamed control")
        }
        val host = ConfidenceHost(snapshot)
        val advisor = RecoveryAdvisor { host.adviceCalls++; RecoveryAdvice.Target(1, confidence, "synthetic") }
        val flow = Flow(
            id = "notes", name = "Browse notes", appPackage = pkg, template = "browse notes",
            examples = emptyList(), slots = emptyList(), steps = listOf(step),
        )
        host.result = ReplayEngine(host, host.guard, stepBudgetMs = 12_000, advisor = advisor, popupRules = false).run(flow, emptyMap())
        return host
    }

    private class ConfidenceHost(private var snapshot: ScreenSnapshot) : ReplayHost {
        val guard = SafetyGuard()
        val actions = mutableListOf<PlannedAction>()
        var adviceCalls = 0
        var result: ReplayResult? = null
        private var clock = 0L
        private var nextId = 10L

        override fun current() = snapshot
        override suspend fun captureForAi() = snapshot.copy(id = nextId++).also { snapshot = it }
        override fun nowMs() = clock.also { clock += 200 }
        override suspend fun awaitSettled(afterId: Long, timeoutMs: Long) = snapshot.also { clock += 700 }
        override suspend fun perform(action: PlannedAction, context: GateContext): ActionOutcome {
            actions += action
            snapshot = screen(snapshot.packageName.orEmpty(), nextId++) { text("Completed") }
            return ActionOutcome.Performed(snapshot, guard.onSnapshot(snapshot))
        }
        override suspend fun ask(question: String, choices: List<String>): String? = null
        override fun say(text: String) = Unit
    }
}
