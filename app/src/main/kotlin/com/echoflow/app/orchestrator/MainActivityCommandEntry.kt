package com.echoflow.app.orchestrator

import kotlin.coroutines.AbstractCoroutineContextElement
import kotlin.coroutines.CoroutineContext

internal class MainActivityCommandEntry : AbstractCoroutineContextElement(Key) {
    @Volatile var isActive: Boolean = true
        private set

    fun invalidate() { isActive = false }

    companion object Key : CoroutineContext.Key<MainActivityCommandEntry>
}
