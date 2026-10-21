package com.echoflow.app.llm

import com.echoflow.core.model.ScreenSnapshot
import com.echoflow.core.safety.AiScreenPolicy
import com.echoflow.core.safety.AiScreenPolicy.Decision
import com.echoflow.core.safety.SafetyGuard
import com.echoflow.core.safety.ScreenVerdict
import com.echoflow.app.orchestrator.MainActivityCommandEntry

internal object CommandScreenSafety {
    fun allows(snapshot: ScreenSnapshot?, guard: SafetyGuard): Boolean = AiScreenPolicy.allows(snapshot, guard)

    fun allowsCommand(capture: CommandScreenCapture?, guard: SafetyGuard, entry: MainActivityCommandEntry?): Boolean =
        evaluateCommand(capture, guard, entry) == Decision.ALLOWED

    fun evaluateCommand(capture: CommandScreenCapture?, guard: SafetyGuard, entry: MainActivityCommandEntry?): Decision {
        if (entry != null) {
            // Missing or invalid MainActivity proof is never treated as an external screen capture.
            if (!entry.isActive || capture != CommandScreenCapture.MainActivity) return Decision.NO_CAPTURE
            return if (guard.isTripped) Decision.GUARD_TRIPPED else Decision.ALLOWED
        }
        return AiScreenPolicy.evaluate((capture as? CommandScreenCapture.External)?.snapshot, guard)
    }

    fun allowsVerdict(verdict: ScreenVerdict): Boolean = AiScreenPolicy.allowsVerdict(verdict)
}

internal object CommandGateLog {
    fun write(decision: Decision, debug: Boolean, log: (String, String) -> Unit) {
        if (debug) log("EchoGate", "command gate: ${decision.name}")
    }
}
