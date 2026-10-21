package com.echoflow.app.store

import com.echoflow.core.flow.Flow
import com.echoflow.core.flow.SlotDef
import com.echoflow.core.flow.SlotType
import com.echoflow.core.flow.Step
import com.echoflow.core.runlog.RunRecord
import com.echoflow.core.runlog.RunStatus
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.asCoroutineDispatcher
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.Json
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.io.File
import java.io.IOException
import java.util.concurrent.Executors
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertFailsWith
import kotlin.test.assertNull
import kotlin.test.assertTrue

@OptIn(ExperimentalCoroutinesApi::class)
internal class StorageBehaviorTest {
    @TempDir lateinit var directory: File
    private val lesson = Flow("f1", "Search music", "example.app", template = "search music", examples = listOf("search music"), slots = emptyList(), steps = emptyList())
    private fun run(at: Long) = RunRecord("f1", "search music", "f1", "search music", startedAtMs = at, status = RunStatus.COMPLETED, message = "Done")

    @Test fun `existing lesson and history JSON keep their schema filenames and values`() = runTest {
        val lessons = File(directory, "flows").apply { mkdirs() }
        val history = File(directory, "runs").apply { mkdirs() }
        File(lessons, "f1.json").writeText("""{"id":"f1","name":"Search music","appPackage":"example.app","template":"search {query}","examples":["search jazz"],"slots":[{"name":"query","type":"TEXT","taughtValue":"jazz"}],"steps":[{"type":"launch","packageName":"example.app"}],"futureField":true}""")
        File(history, "10-f1.json").writeText("""{"id":"f1","utterance":"search music","flowId":"f1","flowName":"search music","startedAtMs":10,"status":"COMPLETED","message":"Done","futureField":true}""")
        val flowStore = FlowStore(lessons)
        val runStore = RunStore(history)
        val expected = lesson.copy(template = "search {query}", examples = listOf("search jazz"), slots = listOf(SlotDef("query", SlotType.TEXT, "jazz")), steps = listOf(Step.LaunchApp("example.app")))
        assertEquals(expected, flowStore.get("f1"))
        assertEquals(run(10), runStore.last())
        flowStore.save(expected)
        runStore.save(run(10))
        val legacyEncoder = Json { prettyPrint = true; ignoreUnknownKeys = true; encodeDefaults = true }
        assertEquals(legacyEncoder.encodeToString(Flow.serializer(), expected), File(lessons, "f1.json").readText())
        assertEquals(legacyEncoder.encodeToString(RunRecord.serializer(), run(10)), File(history, "10-f1.json").readText())
        assertEquals(listOf("f1.json"), lessons.list()!!.toList())
        assertEquals(listOf("10-f1.json"), history.list()!!.toList())
    }

    @Test fun `unreadable records are counted and retained while healthy records remain usable`() = runTest {
        val store = FlowStore(directory)
        store.save(lesson)
        File(directory, "f2.json").writeText("{incomplete")
        File(directory, "f3.json").mkdir()
        assertEquals(listOf(lesson), store.all())
        assertEquals(2, store.state.value.unreadableFiles)
        assertTrue(store.state.value.loaded)
        assertFailsWith<StorageException.InvalidRecord> { store.get("f2") }
        assertFailsWith<StorageException.InvalidRecord> { store.save(lesson.copy(id = "f2")) }
        assertFailsWith<StorageException.InvalidRecord> { store.delete("f2") }
        assertFailsWith<StorageException.InvalidRecord> { store.rawJson("f2") }
        assertEquals("{incomplete", File(directory, "f2.json").readText())
        assertTrue(File(directory, "f3.json").isDirectory)
        assertNull(store.get("missing"))
    }

    @Test fun `interrupted staging files are ignored on restart without changing saved JSON`() = runTest {
        FlowStore(directory).save(lesson)
        File(directory, ".echoflow-interrupted.tmp").writeText("{incomplete")
        val restarted = FlowStore(directory)
        assertEquals(listOf(lesson), restarted.all())
        assertEquals(0, restarted.state.value.unreadableFiles)
        assertTrue(File(directory, ".echoflow-interrupted.tmp").exists())
    }

    @Test fun `failed replacement keeps old bytes cache and a content-free failure state`() = runTest {
        FlowStore(directory).save(lesson)
        val original = File(directory, "f1.json").readText()
        val writer = AtomicJsonWriter(replace = { _, _ -> throw IOException("synthetic private content") })
        val store = FlowStore(directory, writer)
        store.all()
        val failure = assertFailsWith<StorageException.WriteFailed> { store.save(lesson.copy(name = "Changed")) }
        assertFalse(failure.message!!.contains("synthetic private content"))
        assertEquals(original, File(directory, "f1.json").readText())
        assertEquals(listOf(lesson), store.state.value.records)
        assertTrue(store.state.value.writeFailed)
        assertTrue(directory.list()!!.none { it.endsWith(".tmp") })
    }

    @Test fun `directory failure is reported and constructing a store performs no file IO`() = runTest {
        val missing = File(directory, "not-created")
        val empty = FlowStore(missing)
        assertFalse(missing.exists())
        assertTrue(empty.all().isEmpty())
        assertTrue(empty.state.value.loaded)
        assertFalse(missing.exists())
        val blocked = File(directory, "not-a-directory").apply { writeText("kept") }
        val store = FlowStore(blocked)
        assertFailsWith<StorageException.ReadFailed> { store.all() }
        assertTrue(store.state.value.loadFailed)
        assertFalse(store.state.value.loaded)
        assertEquals("kept", blocked.readText())
    }

    @Test fun `concurrent learned phrases merge with current metadata and cannot resurrect deleted lessons`() = runTest {
        val store = FlowStore(directory)
        store.save(lesson)
        val edited = lesson.copy(name = "Edited lesson", steps = listOf(Step.LaunchApp("example.other")))
        store.save(edited)
        (1..20).map { index -> async(Dispatchers.Default) { store.learnExample("f1", "find music $index") } }.awaitAll()
        val learned = store.get("f1")!!
        assertEquals(edited.name, learned.name)
        assertEquals(edited.steps, learned.steps)
        assertEquals((edited.examples + (1..20).map { "find music $it" }).toSet(), learned.examples.toSet())
        assertFalse(store.learnExample("f1", "SEARCH MUSIC"))
        assertTrue(store.delete("f1"))
        assertFalse(store.learnExample("f1", "late reply"))
        assertNull(store.get("f1"))
        assertFalse(File(directory, "f1.json").exists())
    }

    @Test fun `store observers update on saved data changes without repeated read-only emissions`() = runTest {
        val io = StandardTestDispatcher(testScheduler)
        val store = FlowStore(directory, io = io)
        val observed = mutableListOf<StoreSnapshot<Flow>>()
        backgroundScope.launch(UnconfinedTestDispatcher(testScheduler)) { store.state.collect { observed += it } }
        store.all()
        val loadedEvents = observed.size
        store.all()
        store.get("missing")
        assertEquals(loadedEvents, observed.size)
        store.save(lesson)
        assertEquals(listOf(lesson), observed.last().records)
        val savedEvents = observed.size
        store.all()
        store.get("f1")
        store.rawJson("f1")
        assertEquals(savedEvents, observed.size)
        store.delete("f1")
        assertTrue(observed.last().records.isEmpty())
        assertEquals(savedEvents + 1, observed.size)
    }

    @Test fun `a main caller dispatches blocking writes onto the injected IO dispatcher`() = runTest {
        Executors.newSingleThreadExecutor { task -> Thread(task, "storage-test-io") }.asCoroutineDispatcher().use { io ->
            var writeThread: String? = null
            val writer = AtomicJsonWriter(writeBytes = { stream, bytes -> writeThread = Thread.currentThread().name; stream.write(bytes) })
            val store = FlowStore(directory, writer, io)
            store.save(lesson)
            assertEquals("storage-test-io", writeThread)
            assertEquals(lesson, store.get("f1"))
        }
    }

    @Test fun `a cancelled queued write cannot create a record or publish it`() = runTest {
        val store = FlowStore(directory, io = StandardTestDispatcher(testScheduler))
        val save = launch(UnconfinedTestDispatcher(testScheduler)) { store.save(lesson) }
        save.cancel()
        runCurrent()
        assertFalse(File(directory, "f1.json").exists())
        assertTrue(store.state.value.records.isEmpty())
        assertFalse(store.state.value.loaded)
    }

    @Test fun `concurrent and late history writes retain every run and the actual newest record`() = runTest {
        val store = RunStore(directory)
        (1L..24L).reversed().map { at -> async(Dispatchers.Default) { store.save(run(at)) } }.awaitAll()
        store.save(run(0))
        assertEquals(run(24), store.last())
        assertEquals((24L downTo 0L).toList(), store.recent(100).map { it.startedAtMs })
        assertEquals(25, directory.list()!!.count { it.endsWith(".json") })
    }

    @Test fun `record identifiers cannot write outside the store directory`() = runTest {
        val store = FlowStore(directory)
        for (id in listOf("../outside", "..\\outside", "", "other:stream")) {
            assertFailsWith<StorageException.InvalidIdentifier> { store.save(lesson.copy(id = id)) }
        }
        assertTrue(directory.list()!!.isEmpty())
    }
}
