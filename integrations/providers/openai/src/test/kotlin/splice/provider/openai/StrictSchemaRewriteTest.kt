// What a Responses head asks strict for, read from the request it sends upstream: a rewritten schema still takes every
// answer the caller's own does, holds only keywords the vendor's strict mode takes, and is otherwise sent as written.
package splice.provider.openai

import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.jsonObject
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import splice.dialect.responses.ResponsesOutputSchemaPolicy.StrictWithin
import splice.dialect.responses.StrictSchemaSubset
import splice.provider.openai.output.OpenAiStrictOutput
import java.nio.file.Path

class StrictSchemaRewriteTest {
    /** The text format sent upstream for [schema] by a head whose vendor's strict mode takes [subset]. */
    private suspend fun formatFor(tmp: Path, subset: StrictSchemaSubset, schema: String): JsonObject {
        val quirks = OpenAiQuirks().defaultQuirks()
        val rig = ResponsesHeadRig(tmp, quirks.copy(tools = quirks.tools.copy(outputSchema = StrictWithin(subset))))
        rig.start()
        try {
            rig.turn(
                """"messages":[{"role":"user","content":"go"}],""" +
                    """"tools":[{"name":"StructuredOutput","input_schema":$schema}]""",
                """{"x":null}""",
            )
        } finally {
            rig.stop()
        }
        return rig.sent.getValue("text").jsonObject.getValue("format").jsonObject
    }

    private fun assertSentAsWritten(format: JsonObject, schema: String) {
        assertEquals("false", format["strict"].toString())
        assertEquals(Json.parseToJsonElement(schema), format["schema"])
    }

    @Test
    fun `an optional field whose enum rules out null is made nullable around the enum`(@TempDir tmp: Path) =
        runBlocking {
            val format = formatFor(
                tmp,
                OpenAiStrictOutput.subset(),
                """{"type":"object","properties":{"x":{"type":["string","null"],"enum":["a"]}}}""",
            )
            assertEquals(
                Json.parseToJsonElement(
                    """{"type":"object","properties":{"x":{"anyOf":[{"type":["string","null"],"enum":["a"]},""" +
                        """{"type":"null"}]}},"additionalProperties":false,"required":["x"]}""",
                ),
                format["schema"],
            )
        }

    @Test
    fun `a rewrite that needs a keyword strict refuses is not made`(@TempDir tmp: Path) = runBlocking {
        val schema = """{"type":"object","properties":{"x":{"type":"string","enum":["a"]}}}"""
        val subset = OpenAiStrictOutput.subset()
        val format = formatFor(tmp, subset.copy(keywords = subset.keywords - "anyOf"), schema)
        assertSentAsWritten(format, schema)
    }

    @Test
    fun `additionalProperties written as text is not asked for under strict`(@TempDir tmp: Path) = runBlocking {
        val schema = """{"type":"object","properties":{"x":{"type":"string"}},"additionalProperties":"false"}"""
        val open = OpenAiStrictOutput.subset().copy(closedObjects = false, everyKeyRequired = false)
        assertSentAsWritten(formatFor(tmp, open, schema), schema)
    }
}
