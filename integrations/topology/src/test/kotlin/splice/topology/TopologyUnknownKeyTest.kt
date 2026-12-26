// NEW: v0.4.0 compatibility statement (README "Compatibility") — `splice.toml` keys are a contract, and
// this is half of what holds it: the parser names a key the schema does not declare, so a key
// dropped or renamed in the schema fails ExampleConfigTest (the committed example uses the keys) instead
// of being ignored on every operator's file. TopologyDiscoveryParseTest's header asserted the refusal in
// prose; nothing tested it. 0.8.0: the line is left out and named, and the provider it sits in is read without it.
package splice.topology

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

class TopologyUnknownKeyTest {

    private fun provider(extra: String) = TopologyLoader.parse(
        """
        [providers.openrouter]
        dialect = "openai-chat"
        base_url = "https://openrouter.ai/api/v1"
        auth = { kind = "api-key", env = "OPENROUTER_API_KEY" }
        $extra
        """.trimIndent(),
    )

    @Test
    fun `a key the schema does not declare is left out and named, never ignored in silence`() {
        val plain = provider("")
        assertEquals("https://openrouter.ai/api/v1", plain.providers.getValue("openrouter").baseUrl)
        assertTrue(plain.off.isEmpty(), plain.off.toString())

        val misspelled = provider("base_uri = \"https://example.invalid\"")
        assertEquals(plain.providers, misspelled.providers)
        val left = misspelled.off.single()
        assertEquals("providers.openrouter.base_uri is left out (line 5)", left.text().substringBefore(':'))
    }
}
