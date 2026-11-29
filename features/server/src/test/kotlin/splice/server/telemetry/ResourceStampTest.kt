// Regression tests for B7: OTLP/JSON snake_case envelope normalization, identity stamping, and rejection
// of unrecognized, ambiguous, or malformed payloads instead of forwarding raw un-stamped client bodies.
package splice.server.telemetry

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Test
import splice.core.topology.OtlpIdentityAttributes

internal class ResourceStampTest {
    private val jsonStamp = JsonStamp()
    private val stamp = ResourceStamp(TEST_PERSON, TEST_TEAM, OtlpIdentityAttributes())

    @Test
    fun `snake_case metrics, logs, and spans envelopes are canonicalized and stamped`() {
        val cases = listOf(
            Triple(OtlpSignal.METRICS, "resource_metrics", "resourceMetrics"),
            Triple(OtlpSignal.LOGS, "resource_logs", "resourceLogs"),
            Triple(OtlpSignal.TRACES, "resource_spans", "resourceSpans"),
        )
        for ((signal, snakeKey, camelKey) in cases) {
            val payload = """{"$snakeKey":[{"resource":{"attributes":[
                {"key":"user.email","value":{"string_value":"spoof@evil.test"}},
                {"key":"splice.person","value":{"stringValue":"spoof@evil.test"}},
                {"key":"service.name","value":{"string_value":"claude-code"}}]},
                "scope_items":[{"name":"keep-me"}]}]}"""
            val out = checkNotNull(jsonStamp.stamped(signal, payload.encodeToByteArray(), stamp))
            val root = Json.parseToJsonElement(out.decodeToString()).jsonObject
            assertEquals(setOf(camelKey), root.keys)
            val entry = root.getValue(camelKey).jsonArray.single().jsonObject
            assertEquals(
                "keep-me",
                entry.getValue("scope_items").jsonArray.single().jsonObject.getValue("name").jsonPrimitive.content,
            )
            val attrs = entry.getValue("resource").jsonObject.getValue("attributes").jsonArray.associate { item ->
                val value = item.jsonObject.getValue("value").jsonObject
                val text = (value["stringValue"] ?: value.getValue("string_value")).jsonPrimitive.content
                item.jsonObject.getValue("key").jsonPrimitive.content to text
            }
            assertEquals(
                mapOf(
                    "service.name" to "claude-code",
                    "splice.person" to TEST_PERSON,
                    "user.email" to TEST_PERSON,
                    "splice.team" to TEST_TEAM,
                ),
                attrs,
            )
        }
    }

    @Test
    fun `snake_case entry with missing or null resource receives stamped server identity`() {
        val payload = """{"resource_metrics":[{"scope_metrics":[]},{"resource":null,"scope_metrics":[]}]}"""
        val out = checkNotNull(jsonStamp.stamped(OtlpSignal.METRICS, payload.encodeToByteArray(), stamp))
        val entries = Json.parseToJsonElement(out.decodeToString()).jsonObject.getValue("resourceMetrics").jsonArray
        assertEquals(2, entries.size)
        for (entry in entries) {
            val attrs = entry.jsonObject.getValue("resource").jsonObject.getValue("attributes").jsonArray.associate {
                it.jsonObject.getValue("key").jsonPrimitive.content to
                    it.jsonObject.getValue("value").jsonObject.getValue("stringValue").jsonPrimitive.content
            }
            assertEquals(
                mapOf(
                    "splice.person" to TEST_PERSON,
                    "user.email" to TEST_PERSON,
                    "splice.team" to TEST_TEAM,
                ),
                attrs,
            )
        }
    }

    @Test
    fun `ambiguous camelCase and snake_case envelopes in the same payload are rejected`() {
        val metrics = """{"resourceMetrics":[],"resource_metrics":[{"resource":{"attributes":[]}}]}"""
        val logs = """{"resourceLogs":[],"resource_logs":[]}"""
        val traces = """{"resourceSpans":[],"resource_spans":[]}"""
        assertNull(jsonStamp.stamped(OtlpSignal.METRICS, metrics.encodeToByteArray(), stamp))
        assertNull(jsonStamp.stamped(OtlpSignal.LOGS, logs.encodeToByteArray(), stamp))
        assertNull(jsonStamp.stamped(OtlpSignal.TRACES, traces.encodeToByteArray(), stamp))
    }

    @Test
    fun `unrecognized envelopes, wrong signal keys, extra keys, and duplicate keys are rejected`() {
        val rejected = listOf(
            OtlpSignal.METRICS to """{}""",
            OtlpSignal.METRICS to """{"unknown":[]}""",
            OtlpSignal.METRICS to """{"resource_logs":[]}""",
            OtlpSignal.LOGS to """{"resourceMetrics":[]}""",
            OtlpSignal.TRACES to """{"resourceSpans":[],"unexpected":true}""",
            OtlpSignal.METRICS to """{"resourceMetrics":[],"resourceMetrics":[{"resource":{}}]}""",
            OtlpSignal.LOGS to """{"resourceLogs":[{"resource":{"attributes":[
                {"key":"service.name","key":"user.email","value":{"stringValue":"spoof"}}]}}]}""",
        )
        for ((signal, payload) in rejected) {
            assertNull(jsonStamp.stamped(signal, payload.encodeToByteArray(), stamp), "must reject: $payload")
        }
    }

    @Test
    fun `malformed resource, attributes, or non-string attribute keys are rejected`() {
        val malformed = listOf(
            """{"resource_metrics":"not-an-array"}""",
            """{"resource_metrics":["not-an-object"]}""",
            """{"resource_metrics":[{"resource":"not-an-object"}]}""",
            """{"resource_metrics":[{"resource":{"attributes":"not-an-array"}}]}""",
            """{"resource_metrics":[{"resource":{"attributes":["not-an-object"]}}]}""",
            """{"resource_metrics":[{"resource":{"attributes":[{"key":123,"value":{"stringValue":"x"}}]}}]}""",
            """not-json""",
        )
        for (payload in malformed) {
            assertNull(
                jsonStamp.stamped(OtlpSignal.METRICS, payload.encodeToByteArray(), stamp),
                "must reject: $payload",
            )
        }
    }
}

private const val TEST_PERSON = "ada@team.example"
private const val TEST_TEAM = "platform"
