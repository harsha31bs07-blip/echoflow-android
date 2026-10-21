package com.echoflow.app.llm

import org.junit.jupiter.api.Test
import kotlin.test.assertEquals

internal class RelayUrlPolicyTest {
    @Test fun `release accepts HTTPS but never HTTP including loopback`() {
        assertEquals("https://relay.example", RelayUrlPolicy.resolve("https://relay.example/", debug = false))
        for (url in listOf("http://127.0.0.1:8787", "http://localhost:8787", "http://relay.example")) {
            assertEquals("", RelayUrlPolicy.resolve(url, debug = false))
        }
    }

    @Test fun `debug HTTP accepts only the adb reverse loopback port`() {
        for (host in listOf("localhost", "127.0.0.1")) {
            assertEquals("http://$host:8787", RelayUrlPolicy.resolve("http://$host:8787/", debug = true))
        }
        for (url in listOf("http://192.168.1.2:8787", "http://10.0.2.2:8787", "http://localhost.example:8787",
            "http://127.0.0.1:8080", "http://127.0.0.1:8787/other", "http://127.0.0.1:8787?x=1",
            "http://user:pass@127.0.0.1:8787", "https://user:pass@relay.example", "file:///tmp/relay", "not a URL")) {
            assertEquals("", RelayUrlPolicy.resolve(url, debug = true), url)
        }
    }
}
