package splice.models.discovery

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Test
import splice.core.util.JsonScalars
import splice.core.util.JsonWire

class CodexMessageValuesTest {
    @Test
    fun `model messages and their persisted cache match immutable typed catalog values`() {
        val bytes = checkNotNull(javaClass.getResourceAsStream("/codex-model-messages-0.179.json"))
            .use { it.readAllBytes() }
        val vectors = Json.parseToJsonElement(bytes.decodeToString()).jsonObject
        assertEquals("def35dcf1e9d26e96d542cbe87d9db15d088cb6b", JsonScalars.str(vectors, "sourceRevision"))
        val cases = vectors.getValue("cases").jsonArray.map { it.jsonObject }
        assertEquals(CASES, cases.map { JsonScalars.str(it, "id") })
        for (case in cases) {
            val result = ModelMetadataProbe.evaluate(case.getValue("input").jsonObject)
            for (destination in listOf("metadata", "cached_metadata")) {
                val row = (result.getValue(destination) as JsonArray).single() as JsonObject
                val expected = case.getValue("expected")
                val actual = row.getValue("model_messages")
                assertEquals(expected, actual, "${JsonScalars.str(case, "id")}: $destination")
                assertEquals(JsonWire.string(expected), JsonWire.string(actual), "typed catalog key order")
            }
        }
    }
}

private val CASES = List(5) { "model-message-prefix-$it" } +
    listOf("api/model_metadata/2b82e8a9aac4c6c23764", "model-message-budget", "model-message-budget-null")
