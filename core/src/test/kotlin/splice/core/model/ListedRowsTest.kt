// Core's single source of truth for model-list rows and the names each row answers to (including dialect undated
// aliases), shared by discovery (UpstreamRosterParser) and `splice add` (AddChecks).
package splice.core.model

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.jsonObject
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Test
import splice.core.topology.Dialect

class ListedRowsTest {
    private fun row(text: String): JsonObject = Json.parseToJsonElement(text).jsonObject

    @Test
    fun `an anthropic dated row carries its undated name once alongside listed aliases`() {
        assertEquals(
            listOf("claude-haiku-4-5"),
            ListedRows.aliases(row("""{"id":"claude-haiku-4-5-20251001"}"""), Dialect.ANTHROPIC_PASSTHROUGH),
        )
        assertEquals(
            listOf("haiku-latest", "claude-haiku-4-5"),
            ListedRows.aliases(
                row("""{"id":"claude-haiku-4-5-20251001","aliases":["haiku-latest"]}"""),
                Dialect.ANTHROPIC_PASSTHROUGH,
            ),
        )
        assertEquals(
            listOf("claude-haiku-4-5"),
            ListedRows.aliases(
                row("""{"id":"claude-haiku-4-5-20251001","aliases":["claude-haiku-4-5"]}"""),
                Dialect.ANTHROPIC_PASSTHROUGH,
            ),
        )
    }

    @Test
    fun `undated ids, non-anthropic dialects, and null dialect add no undated alias`() {
        val dated = row("""{"id":"claude-haiku-4-5-20251001"}""")
        assertEquals(emptyList<String>(), ListedRows.aliases(dated, Dialect.OPENAI_CHAT))
        assertEquals(emptyList<String>(), ListedRows.aliases(dated, Dialect.OPENAI_RESPONSES))
        assertEquals(emptyList<String>(), ListedRows.aliases(dated))
        assertEquals(
            emptyList<String>(),
            ListedRows.aliases(row("""{"id":"claude-haiku-4-5"}"""), Dialect.ANTHROPIC_PASSTHROUGH),
        )
    }
}
