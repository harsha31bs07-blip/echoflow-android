package com.echoflow.app.llm

import com.echoflow.core.flow.Flow
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.runTest
import org.junit.jupiter.api.Test
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.net.HttpURLConnection
import java.net.URL
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

internal class RelayInstallTokenTest {
    private val token = "synthetic-install-token"
    private val flow = Flow("music", "Play music", "example.music", template = "play music",
        examples = emptyList(), slots = emptyList(), steps = emptyList())

    @Test fun `debug loopback mocks work without an install token while release refuses HTTP`() = runTest {
        var requests = 0
        val client = GeminiClient(apiKey = { "" }, relayUrl = "http://127.0.0.1:8787", relayTransport = RelayTransport { _, _, _, auth ->
            assertEquals("", auth)
            requests++
            RelayReply(200, """{"lesson_id":"music","params":{},"confidence":0.75}""")
        })
        val result = client.matchIntent("some music please", listOf(flow))
        if (com.echoflow.app.BuildConfig.DEBUG) {
            assertEquals("music", result?.flowId)
            assertEquals(1, requests)
        } else {
            assertNull(result)
            assertEquals(0, requests)
        }
    }

    @Test fun `match sends token only as transport authentication and auth errors fall back`() = runTest {
        val client = RelayMatchClient("https://relay.example", RelayTransport { _, body, _, auth ->
            assertEquals(token, auth)
            assertFalse(body.contains(token))
            RelayReply(401, "")
        }, installToken = token)
        assertNull(client.matchIntent("some music please", listOf(flow)))
        assertEquals("HTTP 401", client.lastError)
    }

    @Test fun `saved token is read afresh on each relay call`() = runTest {
        var saved = token
        val seen = mutableListOf<String>()
        val client = GeminiClient(apiKey = { "" }, relayUrl = "https://relay.example", installToken = { saved },
            relayTransport = RelayTransport { _, _, _, auth -> seen += auth; RelayReply(401, "") })
        client.matchIntent("some music please", listOf(flow))
        saved = "replacement-synthetic-token"
        client.matchIntent("some music please", listOf(flow))
        assertEquals(listOf(token, saved), seen)
        saved = ""
        assertNull(client.matchIntent("some music please", listOf(flow)))
        assertEquals(2, seen.size, "Removing the token must keep subsequent paid matching on device")
    }

    @Test fun `generate authenticates relay only and never redirects its bearer token`() = runBlocking {
        val connections = mutableListOf<FakeConnection>()
        val factory = { url: URL -> FakeConnection(url).also { connections += it } }
        GeminiClient(apiKey = { "" }, relayUrl = "https://relay.example", installToken = { token }, connectionFactory = factory).test()
        val relay = connections.single()
        assertEquals("https://relay.example/generate", relay.url.toString())
        assertEquals(token, relay.getRequestProperty("x-echoflow-install-token"))
        assertNull(relay.getRequestProperty("x-goog-api-key"))
        assertFalse(relay.instanceFollowRedirects)
        assertFalse(relay.body.toString("UTF-8").contains(token))

        connections.clear()
        GeminiClient(apiKey = { "synthetic-google-key" }, relayUrl = "https://relay.example", installToken = { error("Gemini must not read install tokens") }, connectionFactory = factory).test()
        val google = connections.single()
        assertEquals("generativelanguage.googleapis.com", google.url.host)
        assertNull(google.getRequestProperty("x-echoflow-install-token"))
        assertEquals("synthetic-google-key", google.getRequestProperty("x-goog-api-key"))
        assertTrue(google.body.toString("UTF-8").contains("generationConfig"))
    }

    private class FakeConnection(url: URL) : HttpURLConnection(url) {
        val body = ByteArrayOutputStream()
        override fun connect() = Unit
        override fun disconnect() = Unit
        override fun usingProxy() = false
        override fun getOutputStream() = body
        override fun getResponseCode() = 200
        override fun getInputStream() = ByteArrayInputStream("""{"candidates":[{"content":{"parts":[{"text":"{\"ok\":true}"}]}}]}""".toByteArray())
    }
}
