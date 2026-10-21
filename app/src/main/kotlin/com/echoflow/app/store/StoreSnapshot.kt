package com.echoflow.app.store

internal data class StoreSnapshot<T>(
    val records: List<T> = emptyList(),
    val loaded: Boolean = false,
    val unreadableFiles: Int = 0,
    val loadFailed: Boolean = false,
    val writeFailed: Boolean = false,
)
