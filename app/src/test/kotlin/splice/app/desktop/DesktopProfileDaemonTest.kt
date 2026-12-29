// What `POST /api/desktop/on` leaves in Claude (Splice)'s profile and splice's state folder, on a daemon over a fixture
// home: which of the person's own servers and skills go in, the script mod a session loads, and what becomes of the
// plugin lists Desktop owns.
package splice.app.desktop

import io.ktor.client.HttpClient
import io.ktor.client.engine.cio.CIO
import io.ktor.client.request.header
import io.ktor.client.request.post
import io.ktor.client.request.setBody
import io.ktor.client.statement.bodyAsText
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonObject
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import splice.app.Daemon
import splice.core.auth.RefreshAttempt
import splice.core.config.UserHome
import splice.core.testing.TestPorts
import splice.core.util.EnvReader
import splice.desktop.testing.DesktopFixtures
import splice.head.awaitListening
import splice.storage.config.MgmtKey
import splice.storage.config.StatePaths
import splice.topology.TopologyLoader
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.attribute.PosixFilePermissions
import java.util.concurrent.CopyOnWriteArrayList

class DesktopProfileDaemonTest(@param:TempDir private val tmp: Path) {
    private val controlPort = TestPorts.reserve()
    private val home = Files.createDirectories(tmp.resolve("home"))
    private val config = Files.createDirectories(tmp.resolve("config"))
    private val profile = config.resolve("claude-splice/Claude-3p")
    private val daemonLog = CopyOnWriteArrayList<String>()

    @Test
    fun `a server kept out of Desktop is not brought in from the person's regular Desktop either`() {
        val regular = Files.createDirectories(config.resolve("Claude")).resolve("claude_desktop_config.json")
        Files.writeString(regular, """{"mcpServers":{"notes":{"command":"notes"},"exa":{"command":"exa"}}}""")
        val settings = Files.createDirectories(config.resolve("splice")).resolve("splice.toml")
        Files.writeString(settings, "[desktop]\nmcp_exclude = [\"exa\"]\n")
        withDaemon { on ->
            on()
            assertTrue("notes" in servers(), "${servers()}")
            assertFalse("exa" in servers(), "${servers()}")

            val theirs = """{"mcpServers":{"exa":{"command":"/opt/exa"}}}"""
            Files.writeString(profile.resolve("claude_desktop_config.json"), theirs)
            on()
            assertTrue("notes" in servers(), "${servers()}")
            assertTrue("exa" in servers(), "one the person put in this Desktop stays: ${servers()}")
        }
    }

    @Test
    fun `a skill whose listing could not be written is given at the next on`() {
        val mine = Files.createDirectories(home.resolve(".claude/skills/mine"))
        Files.writeString(mine.resolve("SKILL.md"), "---\nname: mine\ndescription: my own\n---\n")
        val plugin = profile.resolve("local-agent-mode-sessions/skills-plugin/org/account")
        Files.createDirectories(plugin.resolve("skills"))
        val manifest = Files.writeString(plugin.resolve("manifest.json"), """{"skills":[]}""")
        withDaemon { on ->
            Files.setPosixFilePermissions(plugin, PosixFilePermissions.fromString("r-xr-xr-x"))
            try {
                on()
            } finally {
                Files.setPosixFilePermissions(plugin, PosixFilePermissions.fromString("rwxr-xr-x"))
            }
            assertEquals("""{"skills":[]}""", Files.readString(manifest))

            on()
            assertTrue("my own" in Files.readString(manifest), Files.readString(manifest))
            assertTrue(Files.isRegularFile(plugin.resolve("skills/mine/SKILL.md")))
        }
    }

    @Test
    fun `a state folder with a line break in its name still gets a script mod that parses`() {
        val state = tmp.resolve("two\nlines")
        withDaemon(state) { on ->
            on()
            val module = Files.readAllLines(state.resolve("splice-scripts/hooks/register.ts"))
            val named = module.single { it.startsWith("const AUTH_FILE = ") }
            assertTrue("""/two\nlines/""" in named && named.endsWith("'"), named)
        }
    }

    // The steer mod is registered in two files Desktop owns. It is laid only beside a pinned Torad Code key.
    @Test
    fun `plugin lists of an unknown shape are left alone and named in the log`() {
        val state = Files.createDirectories(tmp.resolve("state"))
        Files.createFile(state.resolve("torad-code.pub"))
        val org = Files.createDirectories(profile.resolve("local-agent-mode-sessions/acct1/org1"))
        val installed = Files.createDirectories(org.resolve("cowork_plugins")).resolve("installed_plugins.json")
        val settings = org.resolve("cowork_settings.json")
        Files.writeString(installed, """{"version":2,"plugins":["old"]}""")
        Files.writeString(settings, """{"enabledPlugins":["old"]}""")
        withDaemon(state) { on ->
            on()
            assertEquals("""{"version":2,"plugins":["old"]}""", Files.readString(installed))
            assertEquals("""{"enabledPlugins":["old"]}""", Files.readString(settings))
            assertTrue(daemonLog.any { "$installed" in it }, "$daemonLog")
            assertTrue(daemonLog.any { "$settings" in it }, "$daemonLog")
        }
    }

    private fun servers(): Set<String> =
        Json.parseToJsonElement(Files.readString(profile.resolve("claude_desktop_config.json"))).jsonObject
            .getValue("mcpServers").jsonObject.keys

    /** [block] beside a daemon that keeps its state in [state], given `splice desktop on` as the daemon is asked it. */
    private fun withDaemon(state: Path = tmp.resolve("state"), block: suspend (suspend () -> Unit) -> Unit) {
        val vars = mapOf("HOME" to home.toString(), "XDG_CONFIG_HOME" to config.toString())
        val statePaths = StatePaths(baseOverride = state, envReader = EnvReader { vars[it] })
        val mgmt = MgmtKey(statePaths).get()
        UserHome.within(home) {
            DesktopFixtures.within(tmp.resolve("etc/managed-settings.json")) {
                val daemon = Daemon(
                    topology = TopologyLoader.parse(toml()),
                    statePaths = statePaths,
                    log = { daemonLog += it },
                    refreshCall = { _, _ -> RefreshAttempt.Denied("test-denied") },
                )
                runBlocking {
                    daemon.start()
                    try {
                        awaitListening(controlPort)
                        HttpClient(CIO).use { client -> block { on(client, mgmt) } }
                    } finally {
                        daemon.stop()
                    }
                }
            }
        }
    }

    private suspend fun on(client: HttpClient, mgmt: String) {
        val answer = client.post("http://127.0.0.1:$controlPort/api/desktop/on") {
            header("Authorization", "Bearer $mgmt")
            setBody("{}")
        }
        assertEquals(200, answer.status.value, answer.bodyAsText())
    }

    /** One provider that nothing here calls, with the model Desktop is given. */
    private fun toml(): String {
        val key = Files.writeString(tmp.resolve("anthropic.json"), """{"api_key":"sk-fixture"}""")
        return """
            [daemon]
            control_port = $controlPort

            [providers.anthropic]
            dialect = "anthropic-passthrough"
            base_url = "http://127.0.0.1:9"
            auth = { kind = "api-key", file = "$key" }
            [[providers.anthropic.models]]
            id = "claude-opus-5-5"
            context_window = 200000
        """.trimIndent()
    }
}
