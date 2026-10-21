package com.echoflow.app.store

import com.echoflow.core.flow.Flow
import com.echoflow.core.runlog.RunRecord
import com.echoflow.core.runlog.RunStatus
import kotlinx.coroutines.test.runTest
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.io.File
import java.io.IOException
import kotlin.test.assertEquals
import kotlin.test.assertFails

internal class StorageRegressionTest {
    @TempDir lateinit var directory: File
    private val lesson = Flow("f1", "Search music", "example.app", template = "search music", examples = listOf("search music"), slots = emptyList(), steps = emptyList())
    private fun run(at: Long) = RunRecord("f1", "search music", "f1", "search music", startedAtMs = at, status = RunStatus.COMPLETED, message = "Done")
    private val interrupted = AtomicJsonWriter { stream, bytes ->
        stream.write(bytes, 0, bytes.size / 2)
        throw IOException("synthetic write failure")
    }

    @Test fun `interrupted lesson replacement preserves the previous JSON`() = runTest {
        FlowStore(directory).save(lesson)
        val original = File(directory, "f1.json").readText()
        assertFails { FlowStore(directory, interrupted).save(lesson.copy(name = "New lesson")) }
        assertEquals(original, File(directory, "f1.json").readText())
        assertEquals(lesson, FlowStore(directory).get("f1"))
    }

    @Test fun `interrupted run replacement preserves the previous JSON`() = runTest {
        RunStore(directory).save(run(10))
        val original = File(directory, "10-f1.json").readText()
        assertFails { RunStore(directory, interrupted).save(run(10).copy(message = "Changed")) }
        assertEquals(original, File(directory, "10-f1.json").readText())
    }

    @Test fun `a corrupted lesson is reported rather than treated as missing`() = runTest {
        File(directory, "f1.json").writeText("{incomplete")
        assertFails { FlowStore(directory).get("f1") }
        assertEquals("{incomplete", File(directory, "f1.json").readText())
    }

    @Test fun `a corrupted newest run leaves the latest readable history available`() = runTest {
        val store = RunStore(directory)
        store.save(run(100))
        File(directory, "200-f1.json").writeText("{incomplete")
        assertEquals(run(100), store.last())
    }

    @Test fun `history is ordered by numeric start time rather than filename spelling`() = runTest {
        val store = RunStore(directory)
        store.save(run(9))
        store.save(run(10))
        assertEquals(run(10), store.last())
    }
}
