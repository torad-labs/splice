// Whether a system layer's text survived into the final request body, asked of the JSON tree.
package splice.head.turn

import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

class PromptSurvivalTest {
    @Test
    fun `the text is found wherever a string value holds it, not only at the top level`() {
        val layer = "A synthetic layer inside a content block."
        val nested = buildJsonObject {
            put("model", "synthetic")
            put(
                "messages",
                JsonArray(
                    listOf(
                        buildJsonObject {
                            put("role", "system")
                            put(
                                "content",
                                JsonArray(
                                    listOf(
                                        buildJsonObject {
                                            put("type", "text")
                                            put("text", "A preamble.\n\n$layer")
                                        },
                                    ),
                                ),
                            )
                        },
                    ),
                ),
            )
        }

        assertTrue(PromptSurvival.present(nested, layer))
        assertFalse(PromptSurvival.present(nested, "A paragraph this body never carried."))
    }

    @Test
    fun `a non-string value never matches, so a number or a key cannot stand in for a layer`() {
        val body = buildJsonObject {
            put("max_tokens", 8_000)
            put("synthetic_key", true)
        }

        assertFalse(PromptSurvival.present(body, "8000"))
        assertFalse(PromptSurvival.present(body, "synthetic_key"), "a KEY is not a value the wire carried")
    }
}
