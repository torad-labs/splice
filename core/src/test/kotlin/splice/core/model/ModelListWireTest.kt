// What a client reads of a `/v1/models` body splice builds (ModelListWire): one page that Anthropic's clients and
// OpenAI's both parse, and rows that keep what their provider published of a model's date and owner.
package splice.core.model

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.jsonObject
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import java.time.Instant

internal class ModelListWireTest {
    private val wire = ModelListWire()

    private fun fields(text: String): JsonObject = Json.parseToJsonElement(text).jsonObject

    @Test
    fun `a row with nothing of either shape gets both, the provider that serves it named as its owner`() {
        val row = wire.row(fields("""{"id":"grok-4.7","display_name":"Grok 4.7"}"""), owner = "xai")
        assertEquals(JsonPrimitive("model"), row["type"])
        assertEquals(JsonPrimitive("model"), row["object"])
        assertEquals(JsonPrimitive("xai"), row["owned_by"])
        val stamped = (row.getValue("created_at") as JsonPrimitive).content
        assertEquals(JsonPrimitive(Instant.parse(stamped).epochSecond), row["created"])
        assertEquals(JsonPrimitive("Grok 4.7"), row["display_name"])
    }

    @Test
    fun `what a provider published of a model's date and owner stands, and a kind it misnamed is the shape's own`() {
        val published = fields(
            """{"id":"m","object":"chat.model","type":"chat","created":1700000000,""" +
                """"created_at":"2025-02-19T00:00:00Z","owned_by":"meta"}""",
        )
        val row = wire.row(published, owner = "box")
        assertEquals(JsonPrimitive("model"), row["type"])
        assertEquals(JsonPrimitive("model"), row["object"])
        assertEquals(JsonPrimitive(1_700_000_000), row["created"])
        assertEquals(JsonPrimitive("2025-02-19T00:00:00Z"), row["created_at"])
        assertEquals(JsonPrimitive("meta"), row["owned_by"])
    }

    @Test
    fun `a date its provider published in one shape is the same instant in the other`() {
        // Anthropic's list dates a model by `created_at` alone, an OpenAI-compatible one by `created` alone.
        val anthropic = wire.row(fields("""{"id":"claude-opus-5-5","created_at":"2025-02-19T01:00:00+01:00"}"""), "a")
        assertEquals(JsonPrimitive("2025-02-19T01:00:00+01:00"), anthropic["created_at"])
        assertEquals(JsonPrimitive(Instant.parse("2025-02-19T00:00:00Z").epochSecond), anthropic["created"])

        val openAi = wire.row(fields("""{"id":"m","created":1700000000}"""), "box")
        assertEquals(JsonPrimitive(1_700_000_000), openAi["created"])
        assertEquals(JsonPrimitive("2023-11-14T22:13:20Z"), openAi["created_at"])

        // A date that is no RFC 3339 time, or one no four-digit year spells, dates nothing: in the shape the provider
        // left out the row says what a row with no date says.
        val undated = wire.row(fields("""{"id":"m"}"""), "box")
        val unreadable = wire.row(fields("""{"id":"m","created_at":"Feb 19, 2025"}"""), "box")
        assertEquals(undated["created"], unreadable["created"])
        val distant = wire.row(fields("""{"id":"m","created":1700000000000}"""), "box")
        assertEquals(JsonPrimitive(1_700_000_000_000), distant["created"])
        assertEquals(undated["created_at"], distant["created_at"])
    }

    @Test
    fun `a date or owner in a type its shape does not allow is filled as if it were absent`() {
        val row = wire.row(fields("""{"id":"m","created":"1700000000","created_at":17,"owned_by":null}"""), "box")
        assertFalse((row.getValue("created") as JsonPrimitive).isString)
        assertTrue((row.getValue("created_at") as JsonPrimitive).isString)
        assertEquals(JsonPrimitive("box"), row["owned_by"])
    }

    @Test
    fun `a page names itself a list and says where it starts and ends, and an empty one names no row`() {
        val rows = listOf("a", "b").map { wire.row(fields("""{"id":"$it"}"""), "box") }
        val page = wire.page(rows, hasMore = true)
        assertEquals(JsonPrimitive("list"), page["object"])
        assertEquals(rows, page["data"])
        assertEquals(JsonPrimitive(true), page["has_more"])
        assertEquals(JsonPrimitive("a"), page["first_id"])
        assertEquals(JsonPrimitive("b"), page["last_id"])

        val empty = wire.page(emptyList())
        assertEquals(JsonPrimitive(false), empty["has_more"])
        assertEquals(JsonNull, empty["first_id"])
        assertEquals(JsonNull, empty["last_id"])
    }
}
