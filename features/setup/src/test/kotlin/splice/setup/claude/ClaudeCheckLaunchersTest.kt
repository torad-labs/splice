// `splice claude check` names each script on PATH that starts Claude Code. A script that only prints the word, looks the
// program up, or names it in a comment starts nothing and is not named. A daemon on a free port stands in for the real
// one and answers with no old commands.
package splice.setup.claude

import com.sun.net.httpserver.HttpServer
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import splice.core.terminal.TerminalOutput
import splice.core.util.EnvReader
import splice.setup.DaemonUp
import splice.setup.SetupVerbs
import splice.setup.TestHost
import splice.storage.config.MgmtKey
import splice.storage.config.StatePaths
import java.net.InetSocketAddress
import java.nio.file.Files
import java.nio.file.Path

private const val ONLY_NAMES_IT = "names-"
private const val ROUTED = "starts Claude Code through claude-code-router (`ccr code`)"

class ClaudeCheckLaunchersTest {
    @TempDir
    lateinit var root: Path

    private val scripts = mapOf(
        "names-help" to "echo \"claude\"\necho 'usage: x | claude'\nprintf '%s\\n' claude\necho ccr code",
        "names-comment" to "ls # then; claude",
        "names-lookup" to "command -v claude >/dev/null || exit 1",
        "names-function" to "claude() { ls; }",
        "runs-plain" to "cd /w && exec claude \"$@\" # start",
        "runs-env" to "FOO=1 BAR=\"a b\" env -u BAZ nice -n 10 claude",
        "runs-quoted" to "\"/opt/a b/claude\" --resume",
        "runs-variable" to "BIN=\"/opt/c/claude\"\nif [ -x \"\$BIN\" ]; then exec \"\$BIN\" \"$@\"; fi",
        "runs-nested" to "OUT=\"$(claude -p hi)\"\nbash -c 'exec claude'",
        "runs-router" to "exec ccr code \"$@\"",
    )

    @Test
    fun `only a script that runs Claude Code is one of its launchers`() {
        val launchers = checked().filterKeys { it in scripts }

        assertEquals(scripts.keys.filterNot { it.startsWith(ONLY_NAMES_IT) }.toSet(), launchers.keys)
        assertEquals(null, launchers["runs-plain"])
        assertEquals("runs /opt/a b/claude, not the `claude` on PATH", launchers["runs-quoted"])
        assertEquals("runs /opt/c/claude, not the `claude` on PATH", launchers["runs-variable"])
        assertEquals(ROUTED, launchers["runs-router"])
    }

    /** What `splice claude check --json` says of each start: its command, and why it is not on the gateway. */
    private fun checked(): Map<String, String?> {
        val folder = Files.createDirectories(root.resolve("path"))
        scripts.forEach { (name, body) -> Files.writeString(folder.resolve(name), "#!/bin/bash\n$body\n") }
        val said = mutableListOf<String>()
        daemon { env ->
            val host = TestHost.host.copy(out = TerminalOutput { said += it }, daemon = DaemonUp { true })
            val _ = SetupVerbs(host, env).claude(listOf("check", "--json"))
        }
        return Json.parseToJsonElement(said.single()).jsonObject.getValue("starts").jsonArray.map { it.jsonObject }
            .associate { start ->
                start.getValue("command").jsonPrimitive.content to
                    start.getValue("why").jsonPrimitive.takeIf { it.isString }?.content
            }
    }

    private fun daemon(block: (EnvReader) -> Unit) {
        val server = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
        server.createContext("/api/claude/heads") { exchange ->
            val bytes = """{"lane":null,"heads":[]}""".toByteArray()
            exchange.sendResponseHeaders(200, bytes.size.toLong())
            exchange.responseBody.use { it.write(bytes) }
        }
        server.start()
        try {
            val config = root.resolve("splice.toml")
            Files.writeString(config, "[daemon]\ncontrol_port = ${server.address.port}\n")
            val vars = mapOf(
                "HOME" to root.resolve("home").toString(),
                "PATH" to root.resolve("path").toString(),
                "SPLICE_CONFIG" to config.toString(),
                "SPLICE_STATE_DIR" to root.resolve("state").toString(),
            )
            val env = EnvReader { vars[it] }
            val _ = MgmtKey(StatePaths(envReader = env)).get()
            block(env)
        } finally {
            server.stop(0)
        }
    }
}
