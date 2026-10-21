package com.echoflow.app.store

import android.content.Context
import com.echoflow.core.flow.Flow
import com.echoflow.core.runlog.RunRecord
import com.echoflow.core.text.TextNormalizer
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Dispatchers
import java.io.File

/** Taught flows retain the existing JSON format and filesDir/flows filenames. */
internal class FlowStore(
    directory: File,
    writer: AtomicJsonWriter = AtomicJsonWriter(),
    io: CoroutineDispatcher = Dispatchers.IO,
) {
    constructor(context: Context) : this(File(context.filesDir, "flows"))
    private val records = JsonRecordStore(directory, Flow.serializer(), { "${it.id}.json" }, compareBy { it.createdAtMs }, io, writer)
    val state = records.state

    suspend fun all(): List<Flow> = records.all()
    suspend fun get(id: String): Flow? = records.get("$id.json")
    suspend fun save(flow: Flow) = records.save(flow)
    suspend fun delete(id: String): Boolean = records.delete("$id.json")
    suspend fun rawJson(id: String): String? = records.rawJson("$id.json")

    // Re-read under the store lock: late replay persistence must not undo an edit or deletion.
    suspend fun learnExample(id: String, phrase: String): Boolean = records.update("$id.json") { current ->
        val normalized = TextNormalizer.normalize(phrase)
        if (normalized.isBlank() || current.examples.any { TextNormalizer.normalize(it) == normalized }) current
        else current.copy(examples = current.examples + normalized)
    }
}

internal class RunStore(
    directory: File,
    writer: AtomicJsonWriter = AtomicJsonWriter(),
    io: CoroutineDispatcher = Dispatchers.IO,
) {
    constructor(context: Context) : this(File(context.filesDir, "runs"))
    private val records = JsonRecordStore(directory, RunRecord.serializer(), { "${it.startedAtMs}-${it.id}.json" }, compareByDescending { it.startedAtMs }, io, writer)
    val state = records.state

    suspend fun save(run: RunRecord) = records.save(run)
    suspend fun recent(limit: Int = 20): List<RunRecord> = records.all().take(limit)
    suspend fun last(): RunRecord? = recent(1).firstOrNull()
}
