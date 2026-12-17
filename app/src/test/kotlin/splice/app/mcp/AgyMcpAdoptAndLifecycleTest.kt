package splice.app.mcp

import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import splice.app.capability.CapabilityAftercare
import splice.app.cli.desktop.DefaultDesktopHooks
import splice.app.desktop.record.DesktopRecords
import splice.core.config.StatePaths
import splice.core.config.UserHome
import splice.core.mcp.McpHarness
import splice.core.mcp.McpUserRegistry
import splice.core.terminal.TerminalOutput
import splice.core.util.EnvReader
import splice.core.util.SecureFile
import splice.lifecycle.seatd.SeatdRehearsal
import splice.lifecycle.upgrade.UpgradeVerb
import splice.lifecycle.upgrade.VersionedRestart
import splice.upstream.Waiter
import java.nio.file.Files
import java.nio.file.Path

class AgyMcpAdoptAndLifecycleTest {
    @TempDir
    lateinit var tmp: Path

    @Test
    fun `auto-adopt normalizes loopback host, trailing slash, and exa query key while respecting disabled entries`() =
        runBlocking {
            val home = tmp.resolve("home-match")
            val state = tmp.resolve("state-match")
            val paths = StatePaths(baseOverride = state, homeDir = home)
            val agyFile = home.resolve(".gemini").resolve("config").resolve("mcp_config.json")
            Files.createDirectories(agyFile.parent)
            Files.writeString(
                agyFile,
                """{"mcpServers":{""" +
                    """"temple":{"serverUrl":"http://localhost:7740/mcp/"},""" +
                    """"exa":{"serverUrl":"https://mcp.exa.ai/mcp","headers":{"x-api-key":"existing"}},""" +
                    """"muted":{"serverUrl":"https://muted.example/mcp","disabled":true}}}""",
            )
            Files.writeString(
                home.resolve(".claude.json"),
                """{"mcpServers":{""" +
                    """"temple":{"type":"http","url":"http://127.0.0.1:7740/mcp"},""" +
                    """"exa":{"type":"http","url":"https://mcp.exa.ai/mcp?exaApiKey=from-claude"},""" +
                    """"muted":{"type":"http","url":"https://muted.example/mcp"}}}""",
            )

            val env = envFor(home, state)
            val report = McpHarnessSync(home, paths, env, {}, testSeams()).sync(setOf(McpHarness.AGY))
            val outcome = report.outcomes.single()
            assertEquals(listOf("muted"), outcome.unmanagedCollisions)
            val servers = readServers(agyFile)
            assertEquals("http://127.0.0.1:3096/mcp/compact/temple", serverUrl(servers, "temple"))
            assertEquals("http://127.0.0.1:3096/mcp/compact/exa", serverUrl(servers, "exa"))
            assertEquals("https://muted.example/mcp", serverUrl(servers, "muted"))
        }

    @Test
    fun `auto-sync upgrades agy when mcp-registry is absent and prior splice entries exist`() = runBlocking {
        val home = tmp.resolve("home-upgrade-legacy")
        val state = tmp.resolve("state-upgrade-legacy")
        seedAgyInstalled(home)
        val agyFile = home.resolve(".gemini").resolve("config").resolve("mcp_config.json")
        Files.createDirectories(agyFile.parent)
        Files.writeString(
            agyFile,
            """{"mcpServers":{""" +
                """"temple":{"serverUrl":"http://127.0.0.1:7740/mcp"},""" +
                """"ast-grep":{"serverUrl":"http://127.0.0.1:3096/mcp/ast-grep","headers":{"X-Splice-Head":"agy"}}}}""",
        )
        Files.writeString(
            home.resolve(".claude.json"),
            """{"mcpServers":{""" +
                """"temple":{"type":"http","url":"http://127.0.0.1:7740/mcp"},""" +
                """"ast-grep":{"command":"uvx","args":["ast-grep-server"]}}}""",
        )

        val paths = StatePaths(baseOverride = state, homeDir = home)
        val env = envFor(home, state)
        val timing = McpAutoSyncTiming(waiter = Waiter {})
        val autoSync = McpHarnessAutoSync(home, paths, env, {}, testSeams(), timing = timing)

        assertTrue(autoSync.syncOnStartup())
        val servers = readServers(agyFile)
        assertEquals("http://127.0.0.1:3096/mcp/compact/temple", serverUrl(servers, "temple"))
        assertEquals("http://127.0.0.1:3096/mcp/compact/ast-grep", serverUrl(servers, "ast-grep"))
        assertTrue("splice-peers" in servers)
        assertTrue(McpHarness.AGY in McpUserRegistry(paths).read().harnesses)
    }

    @Test
    fun `auto-sync syncs agy when desktop is enabled and stays opt-in when desktop is off`() = runBlocking {
        val home = tmp.resolve("home-desktop")
        val state = tmp.resolve("state-desktop")
        seedAgyInstalled(home)
        val agyFile = home.resolve(".gemini").resolve("config").resolve("mcp_config.json")
        Files.createDirectories(agyFile.parent)
        val initial = """{"mcpServers":{"temple":{"serverUrl":"http://127.0.0.1:7740/mcp"}}}"""
        Files.writeString(agyFile, initial)
        Files.writeString(
            home.resolve(".claude.json"),
            """{"mcpServers":{"temple":{"type":"http","url":"http://127.0.0.1:7740/mcp"}}}""",
        )
        val paths = StatePaths(baseOverride = state, homeDir = home)
        val env = envFor(home, state)
        val timing = McpAutoSyncTiming(waiter = Waiter {})
        val autoSync = McpHarnessAutoSync(home, paths, env, {}, testSeams(), timing = timing)

        assertFalse(autoSync.syncOnStartup())
        assertEquals(initial, Files.readString(agyFile))

        DesktopRecords(paths.desktopFile) {}.update { it.copy(on = true) }
        assertTrue(autoSync.syncOnStartup())
        val servers = readServers(agyFile)
        assertEquals("http://127.0.0.1:3096/mcp/compact/temple", serverUrl(servers, "temple"))
        assertTrue("splice-peers" in servers)
    }

    @Test
    fun `desktop on hook syncs agy mcp servers when agy is installed`() = UserHome.within(tmp.resolve("home-hook")) {
        val home = tmp.resolve("home-hook")
        val state = tmp.resolve("state-hook")
        seedAgyInstalled(home)
        Files.createDirectories(state)
        SecureFile.writeAtomic0600(state.resolve("mgmt-key"), "test-key\n")
        Files.writeString(
            home.resolve(".claude.json"),
            """{"mcpServers":{"dev-notes":{"type":"http","url":"https://mcp.example.invalid/mcp"}}}""",
        )
        val lines = mutableListOf<String>()
        DefaultDesktopHooks.syncAgyMcpIfInstalled(envFor(home, state), TerminalOutput { lines += it })

        val agyFile = home.resolve(".gemini").resolve("config").resolve("mcp_config.json")
        assertTrue(Files.isRegularFile(agyFile))
        val servers = readServers(agyFile)
        assertEquals("http://127.0.0.1:3096/mcp/compact/dev-notes", serverUrl(servers, "dev-notes"))
        assertTrue("splice-peers" in servers)
        assertTrue(lines.any { "Synced Antigravity (agy) MCP servers" in it }, lines.toString())
    }

    @Test
    fun `upgrade aftercare syncs agy mcp servers when agy is installed and desktop is enabled`() {
        val home = tmp.resolve("home-aftercare")
        val state = tmp.resolve("state-aftercare")
        val share = tmp.resolve("share-aftercare")
        val toml = home.resolve("config/splice/splice.toml")
        Files.createDirectories(toml.parent)
        Files.writeString(toml, "[daemon]\nstate_dir = \"$state\"\nauto_update = false\n")
        seedAgyInstalled(home)
        Files.createDirectories(state)
        SecureFile.writeAtomic0600(state.resolve("mgmt-key"), "test-key\n")
        val paths = StatePaths(baseOverride = state, homeDir = home)
        DesktopRecords(paths.desktopFile) {}.update { it.copy(on = true) }
        Files.writeString(
            home.resolve(".claude.json"),
            """{"mcpServers":{"temple":{"type":"http","url":"http://127.0.0.1:7740/mcp"}}}""",
        )
        val env = EnvReader { key ->
            when (key) {
                "HOME" -> home.toString()
                "XDG_CONFIG_HOME" -> home.resolve("config").toString()
                "SPLICE_STATE_DIR" -> state.toString()
                "SPLICE_SHARE_DIR" -> share.toString()
                else -> null
            }
        }
        UserHome.within(home) {
            val outLines = mutableListOf<String>()
            val out = TerminalOutput { outLines += it }
            val verb = UpgradeVerb(
                out,
                out,
                env,
                VersionedRestart { error("aftercare must not restart") },
                aftercare = CapabilityAftercare(env, hub = { emptyList() }, seatd = SeatdRehearsal(env).installer())
                    .aftercare(out),
            )
            assertTrue(verb.upgrade(listOf("--aftercare")))
            val agyFile = home.resolve(".gemini").resolve("config").resolve("mcp_config.json")
            val servers = readServers(agyFile)
            assertEquals("http://127.0.0.1:3096/mcp/compact/temple", serverUrl(servers, "temple"))
            assertTrue("splice-peers" in servers)
            assertTrue(outLines.any { "synced Antigravity (agy) MCP servers" in it }, outLines.toString())
        }
    }

    private fun seedAgyInstalled(home: Path) {
        Files.createDirectories(home.resolve(".gemini").resolve("antigravity-cli"))
    }

    private fun envFor(home: Path, state: Path): EnvReader = EnvReader { key ->
        when (key) {
            "HOME" -> home.toString()
            "XDG_CONFIG_HOME" -> home.resolve("config").toString()
            "SPLICE_STATE_DIR" -> state.toString()
            else -> null
        }
    }

    private fun readServers(file: Path): JsonObject =
        Json.parseToJsonElement(Files.readString(file)).jsonObject.getValue("mcpServers").jsonObject

    private fun serverUrl(servers: JsonObject, name: String): String =
        servers.getValue(name).jsonObject.getValue("serverUrl").jsonPrimitive.content

    private fun testSeams(): McpHarnessSyncSeams = McpHarnessSyncSeams(
        osName = "Linux",
        frontLive = McpFrontCheck { _, _ -> false },
        bearerOverride = { "TEST-BEARER" },
        agyPortProbe = LoopbackPortProbe { _, port -> port == 7740 },
    )
}
