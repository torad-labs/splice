package splice.topology

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import splice.core.topology.Topology

class ModelStampFindingsTest {
    private fun parsed(dialect: String, more: String): Topology = TopologyLoader.parse(
        """
        [providers.box]
        dialect = "$dialect"
        base_url = "http://127.0.0.1:9/v1"
        auth = { kind = "api-key", env = "BOX_KEY" }
        """.trimIndent() + "\n$more\n",
    )

    private fun found(topology: Topology): List<String> =
        CustomProviderChecks(topology, null).findings().map { it.path }

    @Test
    fun `stamps are off unless a chat provider without slot affinity declares them`() {
        val path = listOf("providers.box.model_stamp")
        assertFalse(parsed("openai-chat", "").providers.getValue("box").modelStamp)
        val chat = parsed("openai-chat", "model_stamp = true")
        assertTrue(chat.providers.getValue("box").modelStamp)
        assertEquals(emptyList<String>(), found(chat))
        assertEquals(path, found(parsed("anthropic-passthrough", "model_stamp = true")))
        assertEquals(path, found(parsed("openai-chat", "model_stamp = true\nquirks = { slot_affinity = true }")))
    }
}
