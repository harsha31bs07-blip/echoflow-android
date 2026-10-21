package com.echoflow.app.llm

import com.echoflow.core.flow.Flow
import com.echoflow.core.nlu.Candidate
import com.echoflow.core.nlu.IntentMatcher
import com.echoflow.core.nlu.LlmIntent
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive

/**
 * Matches a command to the saved lessons. Local matching never leaves the phone, so it runs on any
 * screen (starting a run still goes through the safety guard). AI matching is asked only from a
 * screen [isAllowed] approves, before and after the call; otherwise the local result stands.
 */
internal class CommandMatching(
    private val matcher: IntentMatcher,
    private val isAllowed: suspend () -> Boolean,
    private val matchAi: suspend (String, List<Flow>) -> LlmIntent?,
) {
    suspend fun match(text: String, flows: List<Flow>): List<Candidate> {
        currentCoroutineContext().ensureActive()
        val local = matcher.match(text, flows)
        if (local.firstOrNull()?.source in setOf("exact", "template")) return local
        if (!checkAllowed()) return local
        val advice = matchAi(text, flows)
        currentCoroutineContext().ensureActive()
        if (!checkAllowed() || advice == null) return local
        return matcher.match(text, flows, advice)
    }

    private suspend fun checkAllowed(): Boolean = isAllowed().also { currentCoroutineContext().ensureActive() }
}
