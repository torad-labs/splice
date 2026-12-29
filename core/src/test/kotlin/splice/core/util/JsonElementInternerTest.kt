// NEW: exact payload identity rejects collisions and preserves JSON equality, copies, and occurrence counts.
package splice.core.util

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonPrimitive
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Test

class JsonElementInternerTest {
    @Test
    fun `token equivalence agrees with JSON equality for nested arrays and scalar spellings`() {
        val values = listOf(
            JsonNull,
            JsonPrimitive("null"),
            JsonPrimitive("Aa"),
            JsonPrimitive("BB"),
            JsonPrimitive(1),
            JsonPrimitive("1"),
            Json.parseToJsonElement("1.0"),
            Json.parseToJsonElement("1e0"),
            JsonPrimitive(true),
            JsonPrimitive("true"),
            JsonArray(listOf(JsonPrimitive(1), JsonPrimitive(2))),
            JsonArray(listOf(JsonPrimitive(2), JsonPrimitive(1))),
            Json.parseToJsonElement("""{"a":[1,2],"b":null}"""),
            Json.parseToJsonElement("""{"b":null,"a":[1,2]}"""),
        )
        val tokens = JsonElementInterner()
        for (first in values) {
            for (second in values) {
                assertEquals(first == second, tokens.token(first) == tokens.token(second))
            }
        }
    }
}
