// NEW: exact payload identity rejects collisions and preserves JSON equality, copies, and occurrence counts.
package splice.core.util

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonPrimitive
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNotEquals
import org.junit.jupiter.api.Assertions.assertSame
import org.junit.jupiter.api.Test
import java.util.IdentityHashMap

class JsonElementInternerTest {
    @Test
    fun `each raw instance is structurally hashed once including equal copies and collisions`() {
        val calls = IdentityHashMap<JsonElement, Int>()
        val tokens = JsonElementInterner { element ->
            calls[element] = (calls[element] ?: 0) + 1
            element.hashCode()
        }
        val first = Json.parseToJsonElement("""{"content":"Aa"}""")
        val copied = Json.parseToJsonElement("""{"content":"Aa"}""")
        val collision = Json.parseToJsonElement("""{"content":"BB"}""")
        val expected = listOf(first, copied, collision).map(tokens::token)
        repeat(100) {
            assertEquals(expected, listOf(first, copied, collision).map(tokens::token))
        }
        assertEquals(3, calls.size)
        listOf(first, copied, collision).forEach { assertEquals(1, calls[it]) }
        assertSame(expected[0], expected[1])
        assertNotEquals(expected[0], expected[2])
    }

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
