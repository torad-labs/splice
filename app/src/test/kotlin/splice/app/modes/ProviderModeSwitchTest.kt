// 0.7.0: a mode is switched per provider. On a splice.toml with only [providers.*], `[modes.<name>] heads.<provider>`
// boots, and a gateway session on that provider is offered the mode's tools while another provider's is not.
// PUT /api/modes switches a mode for one provider the same way, and a head's name is no provider. Before, both the boot
// read and the switch took only a head's name, so on a providers-only install a mode could be on for every session or
// for none.
package splice.app.modes

import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonObject
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertInstanceOf
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import splice.core.testing.TestPorts
import splice.core.topology.Topology
import splice.core.topology.gateway.BooksKeys
import splice.harness.agent.AgentSession
import splice.modes.api.ModeCatalogReader
import splice.modeshost.DaemonModes
import splice.modeshost.ModeRows
import splice.modeshost.ModeSwitch
import splice.modeshost.ModeTools
import splice.modeshost.Switched
import splice.topology.ConfigFindings
import splice.topology.ConfigRead
import splice.topology.TopologyLoader
import splice.topology.TopologyParse
import splice.topology.TopologyWriter
import java.nio.file.Files
import java.nio.file.Path

private val PROVIDERS_ONLY = """
    [providers.local]
    dialect = "openai-chat"
    base_url = "http://127.0.0.1:9/v1"
    auth = { kind = "api-key", env = "LOCAL_KEY" }
    [[providers.local.models]]
    id = "m"
    context_window = 200000

    [providers.other]
    dialect = "openai-chat"
    base_url = "http://127.0.0.1:9/v1"
    auth = { kind = "api-key", env = "OTHER_KEY" }
    [[providers.other.models]]
    id = "m"
    context_window = 200000
""".trimIndent() + "\n"

class ProviderModeSwitchTest {
    private val catalog = ModeCatalogReader(Thread.currentThread().contextClassLoader).read()

    private fun modes(state: Path, topology: Topology) =
        DaemonModes(catalog, topology.modes, topology.providers.keys.toList(), state)

    /** The template mode's tools a session on the door is offered by the gateway route for [provider], by the label it
     *  shows; the modes on by default are offered beside them. */
    private fun offered(modes: DaemonModes, topology: Topology, provider: String): List<String> {
        // The key the gateway's route for the provider builds its harness under.
        val key = BooksKeys(topology).forProvider(provider)
        val offer = runBlocking { ModeTools(modes, key).offer(AgentSession("s1", null, key, "m", "door")) }
        return offer.tools.map { it.label }
            .filter { it.startsWith("template:") }
    }

    @Test
    fun `a mode splice toml turns on for one provider boots, and reaches that provider's sessions only`(
        @TempDir tmp: Path,
    ) {
        val text = PROVIDERS_ONLY + "\n[modes.template]\nheads = { local = true }\n"

        val read = ConfigFindings.read(text, tmp.resolve("state"))

        assertInstanceOf(ConfigRead.Ready::class.java, read, read.toString())
        val topology = (read as ConfigRead.Ready).topology
        val modes = modes(tmp.resolve("state"), topology)
        assertEquals(listOf("template: say_back"), offered(modes, topology, "local"))
        assertEquals(emptyList<String>(), offered(modes, topology, "other"))
    }

    @Test
    fun `an upgraded file whose mode the console switched on for a head still boots, with the mode on there`(
        @TempDir tmp: Path,
    ) {
        val head = "\n[heads.claude-local]\nprovider = \"local\"\nport = ${TestPorts.reserve()}\n" +
            "discovery_prefix = \"claude-local--\"\npinned_model = \"m\"\n"
        val text = PROVIDERS_ONLY + head + "\n[modes.template]\nheads = { claude-local = true }\n"

        val read = ConfigFindings.read(text, tmp.resolve("state"))

        assertInstanceOf(ConfigRead.Ready::class.java, read, read.toString())
        val topology = (read as ConfigRead.Ready).topology
        assertEquals(mapOf("claude-local" to true), topology.modes.getValue("template").heads)
    }

    @Test
    fun `the switch turns a mode on for one provider, and refuses a head's name as no provider`(@TempDir tmp: Path) {
        val file = tmp.resolve("splice.toml").also { Files.writeString(it, PROVIDERS_ONLY) }
        val writer = TopologyWriter(file, tmp.resolve("backups"), TopologyParse(TopologyLoader::parse))
        val topology = TopologyLoader.parse(PROVIDERS_ONLY)
        val modes = modes(tmp.resolve("state"), topology)
        val switch = ModeSwitch(modes)

        val headName = buildJsonObject { putJsonObject("heads") { put("claude-local", true) } }
        val head = switch.put("template", headName, writer)
        val refused = assertInstanceOf(Switched.Refused::class.java, head)
        assertEquals(400, refused.status)
        assertTrue("claude-local is not a provider splice.toml declares" in refused.error, refused.error)
        assertEquals(PROVIDERS_ONLY, Files.readString(file), "a refused switch writes nothing")

        val on = switch.put("template", buildJsonObject { putJsonObject("heads") { put("other", true) } }, writer)

        assertInstanceOf(Switched.Done::class.java, on)
        val written = TopologyLoader.parse(Files.readString(file)).modes.getValue("template")
        assertEquals(mapOf("other" to true), written.heads)
        assertEquals(listOf("template: say_back"), offered(modes, topology, "other"), "the next request follows it")
        assertEquals(emptyList<String>(), offered(modes, topology, "local"))
        val row = ModeRows(modes).all().getValue("modes").jsonArray.map { it.jsonObject }
            .single { it.getValue("name").jsonPrimitive.content == "template" }
        val other = row.getValue("heads").jsonObject.getValue("other").jsonObject
        assertEquals(JsonPrimitive(true), other.getValue("on"), "GET /api/modes lists it on for that provider: $row")
    }
}
