package com.echoflow.app.llm

import kotlinx.coroutines.suspendCancellableCoroutine
import java.io.ByteArrayOutputStream
import java.net.HttpURLConnection
import java.net.URL
import kotlin.coroutines.resume

internal data class RelayReply(val status: Int, val body: String)

internal fun interface RelayTransport {
    suspend fun post(url: String, body: String, timeoutMs: Long, installToken: String): RelayReply?
}

internal object UrlConnectionRelayTransport : RelayTransport {
    override suspend fun post(url: String, body: String, timeoutMs: Long, installToken: String): RelayReply? = suspendCancellableCoroutine { pending ->
        val connection = (URL(url).openConnection() as HttpURLConnection).apply {
            requestMethod = "POST"
            connectTimeout = timeoutMs.toInt()
            readTimeout = timeoutMs.toInt()
            instanceFollowRedirects = false
            doOutput = true
            setRequestProperty("Content-Type", "application/json")
            setRequestProperty("x-echoflow-client", "1")
            if (installToken.isNotBlank()) setRequestProperty("x-echoflow-install-token", installToken)
        }
        // A blocking socket must not hold the caller past its coroutine deadline.
        val worker = Thread({
            val reply = try {
                if (!pending.isActive) return@Thread
                connection.outputStream.use { it.write(body.toByteArray(Charsets.UTF_8)) }
                val status = connection.responseCode
                if (status != 200) RelayReply(status, "") else connection.inputStream.use { stream ->
                    val bytes = ByteArrayOutputStream()
                    val buffer = ByteArray(4096)
                    while (true) {
                        val count = stream.read(buffer)
                        if (count < 0) break
                        if (bytes.size() + count > 32 * 1024) throw java.io.IOException("Oversized reply")
                        bytes.write(buffer, 0, count)
                    }
                    RelayReply(status, bytes.toString("UTF-8"))
                }
            } catch (_: Exception) {
                null
            } finally {
                connection.disconnect()
            }
            if (pending.isActive) pending.resume(reply)
        }, "EchoFlow-relay-match").apply { isDaemon = true }
        pending.invokeOnCancellation { worker.interrupt(); connection.disconnect() }
        worker.start()
    }
}
