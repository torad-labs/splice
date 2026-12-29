// NEW: daemon.log keeps each launch as a list of quoted words, each word cut at 200 characters. The cut could fall
// inside an escape, and the backslash it left behind escaped the word's closing quote, so the next words read as part
// of it. Asked over HTTP of a real daemon, read off the line it logs.
package splice.app

import io.ktor.client.HttpClient
import io.ktor.client.engine.cio.CIO
import io.ktor.client.request.header
import io.ktor.client.request.post
import io.ktor.client.request.setBody
import io.ktor.client.statement.bodyAsText
import kotlinx.coroutines.runBlocking
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import splice.core.testing.TestPorts
import splice.head.awaitListening
import splice.storage.config.MgmtKey
import splice.storage.config.StatePaths
import splice.topology.TopologyLoader
import java.nio.file.Files
import java.nio.file.Path
import java.util.concurrent.CopyOnWriteArrayList

// One character short of the longest word the log keeps, so an escape after it does not fit whole.
private const val NEARLY_FULL = 199

class LaunchLogFieldDaemonTest {
    @Test
    fun `a long launch word cut at an escape still ends at its own quote`(@TempDir tmp: Path) = runBlocking {
        val controlPort = TestPorts.reserve()
        val headPort = TestPorts.reserve()
        Files.writeString(tmp.resolve("key.json"), """{"api_key":"chat-key"}""")
        val toml = """
            [daemon]
            control_port = $controlPort

            [providers.chat]
            dialect = "openai-chat"
            base_url = "http://127.0.0.1:${TestPorts.reserve()}/v1"
            auth = { kind = "api-key", file = '${tmp.resolve("key.json")}' }
            local = false

            [[providers.chat.models]]
            id = "boreal"
            label = "Boreal"
            context_window = 131072

            [heads.chat]
            provider = "chat"
            port = $headPort
            discovery_prefix = "claude-chat--"
            pinned_model = "boreal"
            claude = { command = "claude-chat", config_dir = '${tmp.resolve(".claude-chat")}' }
        """.trimIndent()
        val file = tmp.resolve("splice.toml")
        Files.writeString(file, toml)
        val statePaths = StatePaths(baseOverride = tmp.resolve("state"))
        val key = MgmtKey(statePaths).get()
        val logged = CopyOnWriteArrayList<String>()
        val daemon = Daemon(
            topology = TopologyLoader.parse(toml),
            statePaths = statePaths,
            log = { logged.add(it) },
            topologyDigest = TopologyLoader.sha256Hex(toml.toByteArray()),
            topologyPath = file,
        )
        val client = HttpClient(CIO)
        val plain = "n".repeat(NEARLY_FULL)
        daemon.start()
        try {
            awaitListening(controlPort, headPort)
            val answer = client.post("http://127.0.0.1:$controlPort/launch/chat") {
                header("Authorization", "Bearer $key")
                header("Content-Type", "application/json")
                setBody("""{"args":["--name","$plain\"","--verbose"]}""")
            }
            assertEquals(200, answer.status.value, answer.bodyAsText())

            val launch = logged.single { "[control] launch chat -> " in it }
            assertTrue("\"--name\", \"$plain\", \"--verbose\"" in launch, launch)
        } finally {
            daemon.stop()
            client.close()
        }
    }
}
