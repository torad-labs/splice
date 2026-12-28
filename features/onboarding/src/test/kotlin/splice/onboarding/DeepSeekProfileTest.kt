// NEW: V4-35 — DeepSeek over its Anthropic-format endpoint. The failure this profile can cause is
// a head that refuses to BOOT, and nothing in the profile source reveals it on inspection, so the
// tests build the head rather than reading the fields back. Nov 30, 2026 (0.7.0): `splice add` writes the provider
// alone, so the catalog is built from the gateway's own selection for it (GatewayProviderRoute), as the daemon serves it.
package splice.onboarding

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import splice.core.topology.Dialect
import splice.core.topology.gateway.GatewayProviderRoute
import splice.topology.TopologyLoader
import java.nio.file.Files
import java.nio.file.Path

class DeepSeekProfileTest {
    private val profile = requireNotNull(AddProfiles().find("deepseek")) { "deepseek profile missing" }

    // GOOD TEST: it caught a real mistake (Nov 28 to Dec 28, 2026).
    @Test
    fun `the emitted topology actually loads`(@TempDir dir: Path) {
        // Slots are flat-mapped to one row per slot, so two slots on one id emit two rows with the
        // same id and modelsFor throws "head model list contains duplicates". A profile can look
        // perfectly reasonable in source and still produce a head that cannot boot.
        val path = dir.resolve("splice.toml")
        Files.writeString(path, DAEMON_BLOCK + AddProfiles().toml(profile, "deepseek"))
        val topology = TopologyLoader.loadOrMaterialize(path)
        assertTrue(topology.heads.isEmpty(), "splice add writes no head")
        // catalogFor is where modelsFor runs, and modelsFor is where the duplicate-id and
        // unknown-slot rules live. Loading alone does NOT reach them — measured, not assumed: a
        // mutation giving one id two slots left this test green until this line existed. Parsing a
        // topology and BUILDING a head from it are different claims and only the second is the one
        // an operator experiences at daemon boot.
        val provider = requireNotNull(topology.providers["deepseek"]) { "deepseek provider absent" }
        assertTrue(provider.models.isEmpty(), "cloud profiles discover models live instead of hardcoding rows")
        val catalog = provider.catalogFor(GatewayProviderRoute("deepseek", provider).selection)
        assertTrue(catalog.models.isEmpty(), "no hardcoded models before live discovery runs")
    }

    // §1 Deviation, 2026-10-10: DeepSeek runs on an API key over the Anthropic wire, Muse on its own login over Responses.
    // GOOD TEST: it caught a real mistake (Nov 28 to Dec 28, 2026).
    @Test
    fun `the deepseek and muse profiles write the auth kind and dialect the spec names`(@TempDir dir: Path) {
        val path = dir.resolve("splice.toml")
        val muse = requireNotNull(AddProfiles().find("muse")) { "muse profile missing" }
        val both = AddProfiles().toml(profile, "deepseek") + AddProfiles().toml(muse, "muse")
        Files.writeString(path, DAEMON_BLOCK + both)

        val topology = TopologyLoader.loadOrMaterialize(path)

        assertEquals("api-key", topology.providers.getValue("deepseek").auth.kind)
        assertEquals(Dialect.ANTHROPIC_PASSTHROUGH, topology.providers.getValue("deepseek").dialect)
        assertEquals("muse-oauth", topology.providers.getValue("muse").auth.kind)
        assertEquals(Dialect.OPENAI_RESPONSES, topology.providers.getValue("muse").dialect)
    }

    // GOOD TEST: it caught a real mistake (Nov 28 to Dec 28, 2026).
    @Test
    fun `a second deepseek provider under another name loads with its own quirks`(@TempDir dir: Path) {
        val path = dir.resolve("splice.toml")
        Files.writeString(
            path,
            DAEMON_BLOCK + AddProfiles().toml(profile, "deepseek") + AddProfiles().toml(profile, "second"),
        )

        val topology = TopologyLoader.loadOrMaterialize(path)

        assertEquals(setOf("deepseek", "second"), topology.providers.keys)
        assertEquals(
            topology.providers.getValue("deepseek").quirks,
            topology.providers.getValue("second").quirks,
            "the second provider carries the same allowlist, not the first one's table twice",
        )
    }

    @Test
    fun `a provider table written twice takes that provider off and is named`() {
        val twice = DAEMON_BLOCK + AddProfiles().toml(profile, "deepseek") + AddProfiles().toml(profile, "deepseek")

        val off = TopologyLoader.parse(twice).offProviders.getValue("deepseek").text()

        assertTrue("is defined twice" in off && "[providers.deepseek]" in off, off)
    }

    // GOOD TEST: it caught a real mistake (Nov 28 to Dec 28, 2026).
    @Test
    fun `the allowlist drops every block DeepSeek reject, redacted_thinking above all`() {
        val quirks = profile.provider.extra.single { it.startsWith("block_allowlist") }
        // DR-118 forwards redacted_thinking verbatim because Anthropic requires it back unchanged.
        // On this endpoint that block is rejected, so it must not survive into the request.
        for (rejected in REJECTED) {
            assertFalse(rejected in quirks, "DeepSeek reject '$rejected' — it must not be allowlisted: $quirks")
        }
        for (supported in SUPPORTED) {
            assertTrue(supported in quirks, "'$supported' is supported and must ride: $quirks")
        }
    }
}

/** Absent from the endpoint's own accepted-variant list, so each of these 400s the request. */
private val REJECTED = listOf(
    "redacted_thinking",
    "search_result",
    "mcp_tool_use",
    "mcp_tool_result",
    "container_upload",
    "code_execution_tool_result",
)

/** All nine the deserializer names. image and document are load-bearing: they were dropped from
 *  every request until 2026-09-16, which is multimodal input and every attached file silently
 *  going nowhere, so they are pinned here by name rather than left to the list's length. */
private val SUPPORTED = listOf(
    "text",
    "tool_reference",
    "image",
    "document",
    "server_tool_use",
    "tool_use",
    "tool_result",
    "web_search_tool_result",
    "thinking",
)
private val DAEMON_BLOCK = """
    [daemon]
    control_port = 3096
""".trimIndent() + "\n"
