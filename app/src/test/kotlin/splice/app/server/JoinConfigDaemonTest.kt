// `[join.<name>]`, the gateways a machine joined, as a start reads them: a table that is not a sound one takes only
// itself off, named by key path in /health and by `splice check-config`, while the sound one beside it stays.
package splice.app.server

import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import splice.app.Daemon
import splice.app.daemon.ConfigPreflight
import splice.core.terminal.TerminalOutput
import splice.core.testing.TestPorts
import splice.core.util.EnvReader
import splice.core.util.LogSink
import splice.head.awaitListening
import splice.storage.config.StatePaths
import splice.topology.TopologyLoader
import java.net.URI
import java.net.http.HttpClient
import java.net.http.HttpRequest
import java.net.http.HttpResponse
import java.nio.file.Files
import java.nio.file.Path

class JoinConfigDaemonTest {
    private val control = TestPorts.reserve()

    /** Each table that is no joined gateway, and what is wrong with it. */
    private val broken = linkedMapOf(
        "schemeless" to "url = \"desk.lan:3443\"",
        "ftp" to "url = \"ftp://ftp.lan\"",
        "login" to "url = \"http://a:b@login.lan\"",
        "path" to "url = \"http://path.lan/door\"",
        "portless" to "url = \"http://port.lan:0\"",
        "empty" to "",
        "Capital" to "url = \"http://capital.lan\"",
        "demo" to "url = \"http://provider.lan\"",
        "again" to "url = \"http://DESK.lan:3443/\"",
    )

    @Test
    fun `each malformed table is left out by name, and check-config names it`(@TempDir home: Path) {
        val config = Files.writeString(home.resolve("splice.toml"), toml())
        val topology = TopologyLoader.loadForBoot(config).topology
        val paths = StatePaths(baseOverride = home.resolve("state"))
        val daemon = Daemon(topology, statePaths = paths, log = LogSink { }, topologyPath = config)
        val left = runBlocking {
            daemon.start()
            try {
                awaitListening(control)
                leftOut()
            } finally {
                daemon.stop()
            }
        }
        assertEquals(broken.keys.map { "join.$it" }.toSet(), left)

        val vars = mapOf("SPLICE_CONFIG" to "$config", "SPLICE_STATE_DIR" to "${home.resolve("state")}")
        val printed = StringBuilder()
        val exit = ConfigPreflight(EnvReader { vars[it] }, TerminalOutput { printed.appendLine(it) }).check()
        assertEquals(3, exit, "$printed")
        broken.keys.forEach { assertTrue("join.$it" in printed, "$it: $printed") }
        assertFalse("join.desk" in printed, "$printed")
    }

    private fun leftOut(): Set<String> {
        val request = HttpRequest.newBuilder(URI.create("http://127.0.0.1:$control/health")).build()
        val answer = HttpClient.newHttpClient().send(request, HttpResponse.BodyHandlers.ofString())
        assertEquals(200, answer.statusCode())
        return Json.parseToJsonElement(answer.body()).jsonObject.getValue("switchedOff").jsonArray
            .map { it.jsonObject.getValue("part").jsonPrimitive.content }
            .toSet()
    }

    private fun toml(): String = """
        [daemon]
        control_port = $control

        [providers.demo]
        dialect = "openai-chat"
        base_url = "https://demo.invalid/v1"
        auth = { kind = "api-key", env = "DEMO_KEY" }
        [[providers.demo.models]]
        id = "m"
        context_window = 128000

        [join.desk]
        url = "http://desk.lan:3443"
    """.trimIndent() + "\n" + broken.map { (name, body) -> "\n[join.$name]\n$body\n" }.joinToString("")
}
