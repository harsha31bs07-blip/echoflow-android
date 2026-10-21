package com.echoflow.app.store

import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.serialization.KSerializer
import kotlinx.serialization.json.Json
import java.io.File
import java.io.IOException

internal class JsonRecordStore<T>(
    private val directory: File,
    private val serializer: KSerializer<T>,
    private val fileName: (T) -> String,
    private val order: Comparator<T>,
    private val io: CoroutineDispatcher,
    private val writer: AtomicJsonWriter,
) {
    private val json = Json { prettyPrint = true; ignoreUnknownKeys = true; encodeDefaults = true }
    private val mutex = Mutex()
    private val mutableState = MutableStateFlow(StoreSnapshot<T>())
    val state = mutableState.asStateFlow()
    private var unreadableNames = emptySet<String>()

    suspend fun all(): List<T> = access { load() }

    suspend fun get(name: String): T? = access {
        checkedFile(name)
        val records = load()
        requireReadable(name)
        records.firstOrNull { fileName(it) == name }
    }

    suspend fun rawJson(name: String): String? = access {
        val file = checkedFile(name)
        val records = load()
        requireReadable(name)
        if (records.none { fileName(it) == name }) return@access null
        try { file.readText() } catch (e: IOException) { readFailed() }
    }

    suspend fun save(record: T) = access {
        val name = fileName(record)
        val file = checkedFile(name)
        val records = load()
        requireReadable(name)
        write(file, record)
        publish(records.filterNot { fileName(it) == name } + record)
    }

    suspend fun update(name: String, transform: (T) -> T): Boolean = access {
        val file = checkedFile(name)
        val records = load()
        requireReadable(name)
        val previous = records.firstOrNull { fileName(it) == name } ?: return@access false
        val updated = transform(previous)
        if (updated == previous) return@access false
        if (fileName(updated) != name) throw StorageException.InvalidIdentifier()
        write(file, updated)
        publish(records.filterNot { fileName(it) == name } + updated)
        true
    }

    suspend fun delete(name: String): Boolean = access {
        val file = checkedFile(name)
        val records = load()
        requireReadable(name)
        if (!file.exists()) return@access false
        if (!file.delete()) writeFailed()
        publish(records.filterNot { fileName(it) == name })
        true
    }

    private suspend fun <R> access(block: () -> R): R = withContext(io) {
        mutex.withLock {
            currentCoroutineContext().ensureActive()
            block()
        }
    }

    private fun load(): List<T> {
        val files = if (!directory.exists()) emptyArray() else
            directory.listFiles { file -> file.extension == "json" } ?: readFailed()
        val invalid = mutableSetOf<String>()
        val records = files.mapNotNull { file ->
            try {
                val record = json.decodeFromString(serializer, file.readText())
                if (fileName(record) == file.name) record else { invalid += file.name; null }
            } catch (e: IOException) {
                invalid += file.name
                null
            } catch (e: IllegalArgumentException) {
                invalid += file.name
                null
            }
        }.sortedWith(order)
        unreadableNames = invalid
        mutableState.value = mutableState.value.copy(records = records, loaded = true, unreadableFiles = invalid.size, loadFailed = false)
        return records
    }

    private fun publish(records: List<T>) {
        mutableState.value = mutableState.value.copy(records = records.sortedWith(order), writeFailed = false)
    }

    private fun write(file: File, record: T) {
        try { writer.write(file, json.encodeToString(serializer, record)) }
        catch (e: IOException) { writeFailed() }
    }

    private fun requireReadable(name: String) {
        if (name in unreadableNames) throw StorageException.InvalidRecord()
    }

    private fun checkedFile(name: String): File {
        if (!name.endsWith(".json") || name == ".json" || name.any { it in "/\\:\u0000" } || File(name).name != name) {
            throw StorageException.InvalidIdentifier()
        }
        return File(directory, name)
    }

    private fun readFailed(): Nothing {
        mutableState.value = mutableState.value.copy(loadFailed = true)
        throw StorageException.ReadFailed()
    }

    private fun writeFailed(): Nothing {
        mutableState.value = mutableState.value.copy(writeFailed = true)
        throw StorageException.WriteFailed()
    }
}
