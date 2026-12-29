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
    fun `snake_case entry with missing or null resource receives stamped server identity`() {
        val payload = """{"resource_metrics":[{"scope_metrics":[]},{"resource":null,"scope_metrics":[]}]}"""
        val out = checkNotNull(jsonStamp.stamped(OtlpSignal.METRICS, payload.encodeToByteArray(), stamp))
        val entries = Json.parseToJsonElement(out.decodeToString()).jsonObject.getValue("resourceMetrics").jsonArray
        assertEquals(2, entries.size)
        for (entry in entries) {
            val written = entry.jsonObject.getValue("resource").jsonObject.getValue("attributes").jsonArray
            val attrs = written.associate {
                it.jsonObject.getValue("key").jsonPrimitive.content to
                    it.jsonObject.getValue("value").jsonObject.getValue("stringValue").jsonPrimitive.content
            }
            assertEquals(attrs.size, written.size, "each attribute is written once: $written")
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
