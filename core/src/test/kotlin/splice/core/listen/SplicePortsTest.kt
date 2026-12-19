package splice.core.listen

import kotlinx.serialization.Serializable
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Test
import splice.core.json.SpliceJson
import splice.core.util.EnvReader

class SplicePortsTest {
    @Serializable
    private data class Payload(val id: String)

    @Test
    fun `McpHubPort defaults to 3095 and honors valid SPLICE_MCP_HUB_PORT overrides`() {
        assertEquals(DEFAULT_MCP_HUB_FRONT_PORT, McpHubPort(EnvReader { null }).resolve())
        assertEquals(4195, McpHubPort(EnvReader { if (it == "SPLICE_MCP_HUB_PORT") " 4195 " else null }).resolve())
        assertEquals(
            DEFAULT_MCP_HUB_FRONT_PORT,
            McpHubPort(EnvReader { if (it == "SPLICE_MCP_HUB_PORT") "99999" else null }).resolve(),
        )
        assertEquals(
            DEFAULT_MCP_HUB_FRONT_PORT,
            McpHubPort(EnvReader { if (it == "SPLICE_MCP_HUB_PORT") "not-a-port" else null }).resolve(),
        )
    }

    @Test
    fun `SpliceJson ignoreUnknown decodes additive fields without failing`() {
        val parsed = SpliceJson.ignoreUnknown.decodeFromString(
            Payload.serializer(),
            """{"id":"ok","extra_ignored":123}""",
        )
        assertEquals(Payload("ok"), parsed)
    }
}
