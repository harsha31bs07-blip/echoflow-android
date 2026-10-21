package com.echoflow.app.llm

import com.echoflow.app.BuildConfig
import com.echoflow.core.decision.DecisionLayer
import com.echoflow.core.flow.Flow
import com.echoflow.core.flow.SlotType
import com.echoflow.core.nlu.LlmIntent
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.doubleOrNull
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.put

internal class RelayMatchClient(
    relayUrl: String,
    private val transport: RelayTransport = UrlConnectionRelayTransport,
    debug: Boolean = BuildConfig.DEBUG,
    private val installToken: String = "",
) {
    private val relayUrl = RelayUrlPolicy.resolve(relayUrl, debug)
    @Volatile var lastError: String? = null
        private set

    suspend fun matchIntent(command: String, flows: List<Flow>): LlmIntent? {
        lastError = null
        if (relayUrl.isBlank() || command.isBlank() || command.length > 1000 || flows.size !in 1..50) return null
        val lessons = flows.mapNotNull { flow ->
            val name = flow.name.trim()
            if (name.isBlank()) return@mapNotNull null
            val boundedName = if (name.length <= 256) name else {
                val prefix = name.take(256)
                val boundary = prefix.indexOfLast { it.isWhitespace() }
                if (boundary >= 216) prefix.take(boundary).trimEnd() else prefix
            }
            flow.copy(name = boundedName)
        }
        if (lessons.isEmpty()) return null
        val body = buildJsonObject {
            put("command", command)
            put("lessons", buildJsonArray {
                lessons.forEach { flow -> add(buildJsonObject {
                    put("lesson_id", flow.id)
                    put("name", flow.name)
                    put("params", buildJsonArray {
                        flow.slots.forEach { slot -> add(buildJsonObject {
                            put("name", slot.name)
                            put("type", if (slot.type == SlotType.NUMBER) "integer" else "string")
                        }) }
                    })
                }) }
            })
            put("safety", buildJsonObject { put("screen", "SAFE") })
        }.toString()
        if (body.toByteArray(Charsets.UTF_8).size > 32 * 1024) return null
        val reply = try {
            withTimeoutOrNull(DEADLINE_MS) { transport.post("${relayUrl.trimEnd('/')}/match", body, DEADLINE_MS, installToken) }
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (_: Exception) {
            null
        }
        if (reply == null) { lastError = "timeout or unavailable"; return null }
        if (reply.status != 200) { lastError = "HTTP ${reply.status}"; return null }
        return runCatching { parse(reply.body, lessons) }.getOrElse { lastError = "bad relay JSON"; null }
    }

    private fun parse(text: String, flows: List<Flow>): LlmIntent? {
        require(text.length <= 8192)
        val trimmed = text.trim()
        val fenced = Regex("^```(?:json)?\\s*([\\s\\S]*?)\\s*```$", RegexOption.IGNORE_CASE).matchEntire(trimmed)
        val result = Json.parseToJsonElement(fenced?.groupValues?.get(1)?.trim() ?: trimmed).jsonObject
        require(result.keys == setOf("lesson_id", "params", "confidence"))
        val params = result["params"] as? JsonObject ?: error("Invalid params")
        val confidence = result["confidence"] as? JsonPrimitive ?: error("Invalid confidence")
        val score = confidence.doubleOrNull ?: error("Invalid confidence")
        require(!confidence.isString && score.isFinite() && score in 0.0..1.0)
        if (result["lesson_id"] == JsonNull) { require(params.isEmpty() && score == 0.0); return null }
        val id = result["lesson_id"] as? JsonPrimitive ?: error("Invalid lesson")
        require(id.isString)
        val flow = flows.singleOrNull { it.id == id.content } ?: error("Unknown lesson")
        val slots = params.mapValues { (name, element) ->
            val definition = flow.slots.singleOrNull { it.name == name } ?: error("Unknown slot")
            val value = element as? JsonPrimitive ?: error("Invalid slot")
            require(value.isString && value.content.isNotBlank() && value.content.length <= 256 && value.content == value.content.trim())
            if (definition.type == SlotType.NUMBER) require(Regex("^[1-9]\\d{0,3}$").matches(value.content))
            value.content
        }
        if (score < DecisionLayer.UNKNOWN_BELOW) return null
        return LlmIntent(flow.id, score, slots)
    }

    private companion object { const val DEADLINE_MS = 3_000L }
}
