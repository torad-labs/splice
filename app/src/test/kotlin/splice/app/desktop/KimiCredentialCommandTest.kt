// custom-provider (issue #680): `auth = { kind = "command" }` on the provider named kimi. A turn through the daemon's
// door reaches Kimi with the key the command printed and Kimi's own headers, as an API key's turn does.
package splice.app.desktop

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
import splice.app.Daemon
import splice.app.DaemonStartup
import splice.core.auth.RefreshAttempt
import splice.core.testing.TestPorts
import splice.head.awaitListening
import splice.storage.config.FileHeldKey
import splice.storage.config.StatePaths
import splice.topology.TopologyLoader
import java.nio.file.Path

private const val PRINTED_KEY = "kimi-key-from-the-command"

class KimiCredentialCommandTest {
    @Test
    fun `a turn is sent with the key the credential command prints`(@TempDir tmp: Path) = runBlocking {
        val kimi = FormatProvider(Format.MESSAGES, "kimi-1", "kimi-ok")
        val port = TestPorts.reserve()
        val paths = StatePaths(baseOverride = tmp.resolve("state"))
        val daemon = Daemon(
            topology = TopologyLoader.parse(
                """
                [daemon]
                control_port = $port
                [providers.kimi]
                dialect = "anthropic-passthrough"
                base_url = "${kimi.baseUrl.removeSuffix("/v1")}"
                auth = { kind = "command", credential_command = "echo $PRINTED_KEY" }
                [[providers.kimi.models]]
                id = "kimi-1"
                context_window = 200000
                """.trimIndent(),
            ),
            statePaths = paths,
            log = {},
            refreshCall = { _, _ -> RefreshAttempt.Denied("test-denied") },
            startup = DaemonStartup(traceStores = gatewayTraceStores(paths)),
        )
        val client = HttpClient(CIO)
        daemon.start()
        try {
            awaitListening(port)
            val terminal = FileHeldKey(paths.terminalKeyFile, "splice-terminal-", "claude", "", {}).get()

            val reply = client.post("http://127.0.0.1:$port/door/v1/messages") {
                header("Authorization", "Bearer $terminal")
                header("Content-Type", "application/json")
                val messages = """[{"role":"user","content":"hello"}]"""
                setBody("""{"model":"claude-kimi--kimi-1","max_tokens":64,"messages":$messages}""")
            }

            val body = reply.bodyAsText()
            assertEquals(200, reply.status.value, body)
            assertTrue("kimi-ok" in body, body)
            val sent = kimi.turns.single().headers
            assertTrue(sent.values.any { PRINTED_KEY in it }, "the printed key is what Kimi was sent: ${sent.keys}")
            assertEquals("splice", sent["x-msh-platform"], "with Kimi's own headers")
        } finally {
            daemon.stop()
            client.close()
            kimi.stop()
        }
    }
}
