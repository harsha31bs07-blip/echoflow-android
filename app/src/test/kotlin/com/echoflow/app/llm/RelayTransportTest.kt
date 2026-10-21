package com.echoflow.app.llm

import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeoutOrNull
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import okhttp3.mockwebserver.SocketPolicy
import org.junit.jupiter.api.Test
import java.util.concurrent.TimeUnit
import kotlin.test.assertEquals
import kotlin.test.assertNull
import kotlin.test.assertTrue

internal class RelayTransportTest {
    @Test fun `HTTP transport sends POST and marker and bounds replies without following redirects`() = runBlocking {
        val server = MockWebServer()
        server.start()
        try {
            server.enqueue(MockResponse().setBody("{}"))
            server.enqueue(MockResponse().setBody("x".repeat(32 * 1024 + 1)))
            server.enqueue(MockResponse().setResponseCode(302).setHeader("Location", server.url("/unexpected")))
            assertEquals(RelayReply(200, "{}"), UrlConnectionRelayTransport.post(server.url("/match").toString(), "{\"command\":\"fixture\"}", 3000, "synthetic-token"))
            val request = server.takeRequest(1, TimeUnit.SECONDS)!!
            assertEquals("POST", request.method)
            assertEquals("/match", request.path)
            assertEquals("application/json", request.getHeader("Content-Type"))
            assertEquals("1", request.getHeader("x-echoflow-client"))
            assertEquals("synthetic-token", request.getHeader("x-echoflow-install-token"))
            assertEquals("{\"command\":\"fixture\"}", request.body.readUtf8())
            assertNull(UrlConnectionRelayTransport.post(server.url("/large").toString(), "{}", 3000, ""))
            assertEquals(RelayReply(302, ""), UrlConnectionRelayTransport.post(server.url("/redirect").toString(), "{}", 3000, "synthetic-token"))
            assertEquals(3, server.requestCount)
        } finally { server.shutdown() }
    }

    @Test fun `a cancelled blocking socket never holds up the caller`() = runBlocking {
        val server = MockWebServer()
        server.enqueue(MockResponse().setSocketPolicy(SocketPolicy.NO_RESPONSE))
        server.start()
        try {
            val started = System.nanoTime()
            val response = withTimeoutOrNull(100) {
                UrlConnectionRelayTransport.post(server.url("/slow").toString(), "{}", 3000, "")
            }
            assertNull(response)
            assertTrue((System.nanoTime() - started) / 1_000_000 < 1000, "Socket cleanup blocked coroutine cancellation")
        } finally { server.shutdown() }
    }
}
