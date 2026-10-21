package com.echoflow.app.llm

import com.echoflow.core.flow.Flow
import com.echoflow.core.flow.SlotDef
import com.echoflow.core.flow.SlotType
import com.echoflow.core.nlu.IntentMatcher
import com.echoflow.core.nlu.LlmIntent
import kotlinx.coroutines.delay
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.junit.jupiter.api.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull
import kotlin.test.assertTrue

@OptIn(kotlinx.coroutines.ExperimentalCoroutinesApi::class)
internal class RelayMatchClientTest {
    private val flow = Flow("pizza", "Order {qty} pizza", "example.pizza", template = "order {qty} pizza",
        examples = listOf("order two pizza"), slots = listOf(SlotDef("qty", SlotType.NUMBER, "2")), steps = emptyList())
    private val valid = """{"lesson_id":"pizza","params":{"qty":"3"},"confidence":0.75}"""

    @Test fun `blank names are skipped and long names are trimmed at a nearby word boundary`() = runTest {
        val longName = "word ".repeat(60)
        val client = RelayMatchClient("https://relay.example", RelayTransport { _, body, _, _ ->
            val lessons = Json.parseToJsonElement(body).jsonObject.getValue("lessons").jsonArray
            assertEquals(2, lessons.size)
            assertEquals("word ".repeat(51).trimEnd(), lessons[0].jsonObject.getValue("name").jsonPrimitive.content)
            assertEquals("x".repeat(256), lessons[1].jsonObject.getValue("name").jsonPrimitive.content)
            RelayReply(200, valid)
        })
        assertEquals("pizza", client.matchIntent("get pizza", listOf(
            flow.copy(id = "blank", name = " \t\n "),
            flow.copy(name = "  $longName  "),
            flow.copy(id = "unbroken", name = "x".repeat(300)),
        ))?.flowId)
    }

    @Test fun `short names are trimmed and an all blank catalog never invokes transport`() = runTest {
        val client = RelayMatchClient("https://relay.example", RelayTransport { _, body, _, _ ->
            val lesson = Json.parseToJsonElement(body).jsonObject.getValue("lessons").jsonArray.single().jsonObject
            assertEquals("Order pizza", lesson.getValue("name").jsonPrimitive.content)
            RelayReply(200, valid)
        })
        assertEquals("pizza", client.matchIntent("get pizza", listOf(flow.copy(name = "  Order pizza\t")))?.flowId)
        val noTransport = RelayMatchClient("https://relay.example", RelayTransport { _, _, _, _ -> error("Blank catalog must stay on device") })
        assertNull(noTransport.matchIntent("get pizza", listOf(flow.copy(name = " \t\n "))))
    }

    @Test fun `match catalog contains names and types but no taught values or examples`() = runTest {
        val privateFlow = flow.copy(
            examples = listOf("private-example-sentinel"),
            slots = listOf(SlotDef("qty", SlotType.NUMBER, "private-taught-sentinel"),
                SlotDef("item", SlotType.TEXT, "private-item-sentinel")),
        )
        val expected = """{"command":"order three pizzas","lessons":[{"lesson_id":"pizza","name":"Order {qty} pizza","params":[{"name":"qty","type":"integer"},{"name":"item","type":"string"}]}],"safety":{"screen":"SAFE"}}"""
        val client = RelayMatchClient("https://relay.example", RelayTransport { _, body, _, _ ->
            assertEquals(Json.parseToJsonElement(expected), Json.parseToJsonElement(body))
            RelayReply(200, valid)
        })
        assertEquals("pizza", client.matchIntent("order three pizzas", listOf(privateFlow))?.flowId)
    }

    @Test fun `relay sends only the structured catalog and maps the response`() = runTest {
        val client = RelayMatchClient("https://relay.example", RelayTransport { url, body, timeout, _ ->
            assertEquals("https://relay.example/match", url)
            assertEquals(3000L, timeout)
            val request = Json.parseToJsonElement(body).jsonObject
            assertEquals(setOf("command", "lessons", "safety"), request.keys)
            assertTrue(body.contains("\"lesson_id\":\"pizza\""))
            assertTrue(body.contains("\"type\":\"integer\""))
            assertTrue(body.contains("\"screen\":\"SAFE\""))
            assertTrue(!body.contains("taughtValue") && !body.contains("examples") && !body.contains("example.pizza"))
            RelayReply(200, valid)
        })
        assertEquals(LlmIntent("pizza", 0.75, mapOf("qty" to "3")), client.matchIntent("get three pizzas", listOf(flow)))
    }

    @Test fun `errors invalid replies unknown IDs and low confidence fall back`() = runTest {
        for (reply in listOf(RelayReply(503, valid), RelayReply(429, valid), RelayReply(200, "{bad"),
            RelayReply(200, valid.replace("pizza", "unknown")), RelayReply(200, valid.replace("0.75", "0.2")),
            RelayReply(200, """{"lesson_id":null,"params":{},"confidence":0}"""))) {
            assertNull(RelayMatchClient("https://relay.example", RelayTransport { _, _, _, _ -> reply })
                .matchIntent("get three pizzas", listOf(flow)))
        }
    }

    @Test fun `relay stops waiting at three seconds and cancels the transport`() = runTest {
        var cancelled = false
        val client = RelayMatchClient("https://relay.example", RelayTransport { _, _, _, _ ->
            try { delay(4000); RelayReply(200, valid) } finally { cancelled = true }
        })
        assertNull(client.matchIntent("get three pizzas", listOf(flow)))
        assertEquals(3000L, testScheduler.currentTime)
        assertTrue(cancelled)
    }

    @Test fun `unavailable AI preserves the local candidates`() = runTest {
        val utterance = "three pizzas would be nice"
        val local = IntentMatcher().match(utterance, listOf(flow))
        var requests = 0
        val matching = CommandMatching(IntentMatcher(), { true }) { _, _ -> requests++; null }
        assertEquals(local, matching.match(utterance, listOf(flow)))
        assertEquals(1, requests)
    }

    @Test fun `exact matches stay on device`() = runTest {
        val matching = CommandMatching(IntentMatcher(), { true }) { _, _ -> error("Exact matches must not call AI") }
        assertEquals("exact", matching.match("order two pizza", listOf(flow))!!.first().source)
    }

    @Test fun `strict parsing excludes malicious slots nonfinite confidence and prose`() = runTest {
        val invalid = listOf(
            """{"lesson_id":"pizza","params":{"password":"private"},"confidence":0.9}""",
            valid.replace("\"3\"", "3"), valid.replace("\"3\"", "\"-3\""),
            valid.replace("0.75", "1e400"), valid.replace("0.75", "\"0.75\""),
            valid.dropLast(1) + ",\"action\":\"pay\"}", "Here's JSON: $valid", valid.replace("0.75", "1.01"),
        )
        for (text in invalid) {
            val client = RelayMatchClient("https://relay.example", RelayTransport { _, _, _, _ -> RelayReply(200, text) })
            assertNull(client.matchIntent("get three pizzas", listOf(flow)))
        }
        val fenced = RelayMatchClient("https://relay.example", RelayTransport { _, _, _, _ -> RelayReply(200, "```json\n$valid\n```") })
        assertEquals(mapOf("qty" to "3"), fenced.matchIntent("get three pizzas", listOf(flow))?.slots)
    }

    @Test fun `network failures retain local candidates and parent cancellation propagates`() = runTest {
        val client = RelayMatchClient("https://relay.example", RelayTransport { _, _, _, _ -> throw java.io.IOException("private details") })
        val matching = CommandMatching(IntentMatcher(), { true }, client::matchIntent)
        assertEquals(IntentMatcher().match("three pizzas would be nice", listOf(flow)), matching.match("three pizzas would be nice", listOf(flow)))
        assertEquals("timeout or unavailable", client.lastError)
        val cancelled = RelayMatchClient("https://relay.example", RelayTransport { _, _, _, _ -> throw kotlinx.coroutines.CancellationException("cancelled") })
        kotlin.test.assertFailsWith<kotlinx.coroutines.CancellationException> { cancelled.matchIntent("get three pizzas", listOf(flow)) }
    }

    @Test fun `empty and oversized requests and release HTTP never invoke transport`() = runTest {
        val transport = RelayTransport { _, _, _, _ -> error("Invalid requests must stay on device") }
        val client = RelayMatchClient("https://relay.example", transport)
        assertNull(client.matchIntent("get pizza", emptyList()))
        assertNull(client.matchIntent("x".repeat(1001), listOf(flow)))
        assertNull(client.matchIntent("get pizza", List(51) { flow.copy(id = "flow$it") }))
        assertNull(client.matchIntent("get pizza", List(50) { flow.copy(id = "flow$it", name = "界".repeat(256)) }))
        assertNull(RelayMatchClient("http://127.0.0.1:8787", transport, debug = false).matchIntent("get pizza", listOf(flow)))
    }

    @Test fun `the app client selects structured matching when no key is pasted`() = runTest {
        var requests = 0
        val client = GeminiClient(apiKey = { "" }, relayUrl = "https://relay.example", installToken = { "synthetic-token" }, relayTransport = RelayTransport { url, _, _, _ ->
            requests++
            assertEquals("https://relay.example/match", url)
            RelayReply(200, valid)
        })
        assertEquals(LlmIntent("pizza", 0.75, mapOf("qty" to "3")), client.matchIntent("get three pizzas", listOf(flow)))
        assertEquals(1, requests)
        // Selection only: never execute a request using a key, even a synthetic one.
        assertTrue(!GeminiClient(apiKey = { "synthetic-key" }, relayUrl = "https://relay.example").viaRelay)
    }

    @Test fun `timeout through the matching cascade preserves local scores and slots`() = runTest {
        val client = RelayMatchClient("https://relay.example", RelayTransport { _, _, _, _ -> delay(4000); RelayReply(200, valid) })
        val matching = CommandMatching(IntentMatcher(), { true }, client::matchIntent)
        val utterance = "three pizzas would be nice"
        val local = IntentMatcher().match(utterance, listOf(flow))
        assertTrue(local.first().source !in setOf("exact", "template"))
        assertEquals(local, matching.match(utterance, listOf(flow)))
        assertEquals(3000L, testScheduler.currentTime)
    }
}
