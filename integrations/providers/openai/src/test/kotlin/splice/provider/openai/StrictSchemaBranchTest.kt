// OpenAI's strict mode makes a caller's optional field nullable, and splice leaves the null out again before the client
// sees the answer. In a union that depends on which branch was answered: one branch may require a field that another
// leaves optional. The client's own schema has to hold every answer it receives, over a real head and HTTP upstream.
package splice.provider.openai

import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.nio.file.Path

/** Branches of the same keys: `a` leaves x out or gives a string, `b` always gives x and may give null. */
private const val LEAVES_OUT = """{"type":"object","properties":{"kind":{"const":"a"},"x":{"type":"string"}},""" +
    """"required":["kind"]}"""
private const val GIVES_NULL = """{"type":"object","properties":{"kind":{"const":"b"},""" +
    """"x":{"type":["string","null"]}},"required":["kind","x"]}"""

/** The same two branches with nothing in an answer that tells them apart. */
private const val UNNAMED_LEAVES_OUT = """{"type":"object","properties":{"id":{"type":"string","pattern":"^a"},""" +
    """"x":{"type":"string"}},"required":["id"]}"""
private const val UNNAMED_GIVES_NULL = """{"type":"object","properties":{"id":{"type":"string","pattern":"^b"},""" +
    """"x":{"type":["string","null"]}},"required":["id","x"]}"""

class StrictSchemaBranchTest {
    private lateinit var rig: ResponsesHeadRig

    @BeforeEach
    fun setUp(@TempDir tmp: Path) = runBlocking {
        rig = ResponsesHeadRig(tmp)
        rig.start()
    }

    @AfterEach
    fun tearDown() = runBlocking { rig.stop() }

    /** The input the client's StructuredOutput call holds when the backend answers [schema] with [answer]. */
    private suspend fun received(schema: String, answer: String): JsonElement {
        val reply = rig.turn(
            """"messages":[{"role":"user","content":"go"}],"tool_choice":{"type":"tool","name":"StructuredOutput"},""" +
                """"tools":[{"name":"StructuredOutput","input_schema":$schema}]""",
            answer,
        )
        val input = reply.lineSequence().filter { it.startsWith("data: ") }
            .map { Json.parseToJsonElement(it.removePrefix("data: ")).jsonObject }
            .mapNotNull { it["delta"] as? JsonObject }
            .mapNotNull { it["partial_json"]?.jsonPrimitive?.content }
            .joinToString("")
        return Json.parseToJsonElement(input)
    }

    private fun schemaOf(field: String): String =
        """{"type":"object","properties":{"value":$field},"required":["value"]}"""

    private fun assertReceives(expected: String, schema: String, answer: String) = runBlocking {
        val input = received(schema, answer)
        assertEquals("true", format()["strict"].toString(), "an answer names its branch, so strict holds it")
        assertEquals(Json.parseToJsonElement(expected), input)
    }

    private fun format(): JsonObject = rig.sent.getValue("text").jsonObject.getValue("format").jsonObject

    @Test
    fun `a null the answered branch requires reaches the client`() = assertReceives(
        expected = """{"value":{"kind":"b","x":null}}""",
        schema = schemaOf("""{"anyOf":[$LEAVES_OUT,$GIVES_NULL]}"""),
        answer = """{"value":{"kind":"b","x":null}}""",
    )

    @Test
    fun `a null the answered branch left optional is left out`() = assertReceives(
        expected = """{"value":{"kind":"a"}}""",
        schema = schemaOf("""{"anyOf":[$GIVES_NULL,$LEAVES_OUT]}"""),
        answer = """{"value":{"kind":"a","x":null}}""",
    )

    @Test
    fun `items of a union of arrays are held to the array that was answered`() = assertReceives(
        expected = """{"value":[{"kind":"b","x":null}]}""",
        schema = schemaOf(
            """{"anyOf":[{"type":"array","items":$LEAVES_OUT},{"type":"array","items":$GIVES_NULL}]}""",
        ),
        answer = """{"value":[{"kind":"b","x":null}]}""",
    )

    @Test
    fun `items of a mixed array are each held to their own branch`() = assertReceives(
        expected = """{"value":[{"kind":"a"},{"kind":"b","x":null}]}""",
        schema = schemaOf("""{"type":"array","items":{"anyOf":[$LEAVES_OUT,$GIVES_NULL]}}"""),
        answer = """{"value":[{"kind":"a","x":null},{"kind":"b","x":null}]}""",
    )

    @Test
    fun `branches an answer cannot tell apart go as written without strict`() = runBlocking {
        val schema = schemaOf("""{"anyOf":[$UNNAMED_LEAVES_OUT,$UNNAMED_GIVES_NULL]}""")
        val input = received(schema, """{"value":{"id":"b1","x":null}}""")
        assertEquals("false", format()["strict"].toString())
        assertEquals(Json.parseToJsonElement(schema), format()["schema"])
        assertEquals(Json.parseToJsonElement("""{"value":{"id":"b1","x":null}}"""), input)
    }
}
