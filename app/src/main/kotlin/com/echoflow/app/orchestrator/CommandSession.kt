package com.echoflow.app.orchestrator

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Job
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.launch
import kotlin.coroutines.AbstractCoroutineContextElement
import kotlin.coroutines.CoroutineContext

internal class CommandSession {
    private var nextId = 0L
    private var current: Operation? = null

    val isBusy: Boolean
        @Synchronized get() = current != null

    @Synchronized
    fun start(scope: CoroutineScope, block: suspend (Operation) -> Unit): Boolean {
        if (current != null) return false
        val operation = Operation(++nextId, this)
        val job = scope.launch(operation, start = CoroutineStart.LAZY) { block(operation) }
        operation.job = job
        // Reserve ownership before dispatch, including before the first matching suspension.
        current = operation
        job.invokeOnCompletion { release(operation) }
        return job.start()
    }

    @Synchronized
    fun cancel(): Boolean {
        val operation = current ?: return false
        // Invalidate first: non-cancellable cleanup must not publish into a new command.
        current = null
        operation.job.cancel()
        return true
    }

    @Synchronized
    private fun release(operation: Operation) {
        if (current === operation) current = null
    }

    @Synchronized
    private fun owns(operation: Operation): Boolean = current === operation && operation.job.isActive

    @Synchronized
    private fun update(operation: Operation, block: () -> Unit): Boolean {
        if (!owns(operation)) return false
        block()
        return true
    }

    internal class Operation internal constructor(
        val id: Long,
        private val session: CommandSession,
    ) : AbstractCoroutineContextElement(Key) {
        internal lateinit var job: Job
        val isCurrent: Boolean get() = session.owns(this)

        fun ensureCurrent() {
            job.ensureActive()
            if (!isCurrent) throw CancellationException("Command is no longer current")
        }

        fun update(block: () -> Unit): Boolean = session.update(this, block)

        companion object Key : CoroutineContext.Key<Operation>
    }
}
