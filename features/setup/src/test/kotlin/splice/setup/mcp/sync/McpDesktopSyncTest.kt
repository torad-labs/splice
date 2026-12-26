package splice.setup.mcp.sync

import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import splice.client.desktop.DesktopAppConfig
import splice.client.mcp.OwnMcpServers
import splice.core.mcp.McpHarness
import splice.core.terminal.TerminalOutput
import splice.core.util.EnvReader
import splice.core.util.LogSink
import splice.desktop.mcp.McpDesktopSync
import splice.desktop.setup.DesktopOwnMcp
import splice.mcp.harness.McpFrontCheck
import splice.mcp.harness.McpHarnessDiscovery
import splice.mcp.harness.McpHarnessSyncSeams
import splice.setup.mcp.McpStdioCommand
import splice.setup.mcp.McpStdioPipes
import splice.setup.mcp.stdio.McpStdioResolution
import splice.setup.mcp.stdio.McpStdioTargets
import splice.storage.config.StatePaths
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.nio.file.Files
import java.nio.file.Path

class McpDesktopSyncTest {
    @TempDir
    lateinit var tmp: Path

    private val home: Path get() = tmp.resolve("home")
    private val state: Path get() = tmp.resolve("state")
    private val paths: StatePaths get() = StatePaths(baseOverride = state, homeDir = home)
    private val env = EnvReader { key ->
        when (key) {
            "SPLICE_STATE_DIR" -> state.toString()
            "SPLICE_CONFIG" -> tmp.resolve("splice.toml").toString()
            "REMOTE_TOKEN" -> "from-env"
            else -> null
        }
    }
    private val seams = McpHarnessSyncSeams(
        osName = "Linux",
        frontLive = McpFrontCheck { _, _ -> false },
        bearerOverride = { "TEST-MCP-BEARER" },
    )

    @Test
    fun `only gateway profiles count toward the limit even when the last app has no config library`() {
        val base = Files.createDirectories(home.resolve(".config"))
        val source = Files.createDirectories(base.resolve("Claude"))
        repeat(2_001) { Files.createDirectory(base.resolve("app-$it")) }
        // Directory iteration order differs by filesystem. Add the profile inside the last existing entry.
        val last = Files.list(base).use { entries -> entries.toList().last() }
        val profile = Files.createDirectory(last.resolve("Claude-3p"))
        val config = "claude_desktop_config.json"
        Files.writeString(source.resolve(config), """{"mcpServers":{"notes":{"command":"notes"}}}""")

        val synced = McpDesktopSync(home, paths, env, "Linux").sync()
        assertEquals(listOf(profile), synced.map { it.profile })
        assertTrue("notes" in Files.readString(profile.resolve(config)))
        assertFalse(Files.exists(profile.resolve("configLibrary")))
    }

    @Test
    fun `H5a discovery and sync agree on native Desktop without following linked gateway targets`() {
        val vars = mapOf("HOME" to home.toString(), "XDG_CONFIG_HOME" to tmp.resolve("other").toString())
        val mac = EnvReader { vars[it] ?: env(it) }
        val root = home.resolve("Library/Application Support")
        val primary = Files.createDirectories(root.resolve("Claude-3p"))
        val beside = Files.createDirectories(root.resolve("claude-splice/Claude-3p"))
        val library = Files.createDirectory(beside.resolve("configLibrary"))
        val elsewhere = Files.createDirectories(tmp.resolve("foreign/Claude-3p"))
        Files.createDirectory(elsewhere.resolve("configLibrary"))
        val linkedRoot = Files.createSymbolicLink(root.resolve("linked-root"), elsewhere.parent)
        val sibling = Files.createDirectory(root.resolve("linked"))
        val linked = Files.createSymbolicLink(sibling.resolve("Claude-3p"), elsewhere)
        val config = "claude_desktop_config.json"
        val source = Files.createDirectory(root.resolve("Claude")).resolve(config)
        val original = """{"mcpServers":{"notes":{"command":"notes"}}}"""
        Files.writeString(source, original)
        val winner = McpHarnessDiscovery(home, mac, "Darwin").discover().single()
        assertEquals(source, winner.sourceFile)
        assertEquals("notes", winner.name)
        // Desktop can see a library through a link; that does not authorize MCP to write through it.
        assertEquals(
            listOf(library, linked.resolve("configLibrary"), linkedRoot.resolve("Claude-3p/configLibrary")),
            DesktopAppConfig(mac, "Darwin").beside().map { it.library },
        )
        val synced = McpDesktopSync(home, paths, mac, "Darwin").sync()
        assertEquals(listOf(primary, beside), synced.map { it.profile })
        for (profile in listOf(primary, beside)) {
            assertTrue("notes" in Files.readString(profile.resolve(config)))
        }
        assertEquals(original, Files.readString(source))
        assertFalse(Files.exists(elsewhere.resolve(config)))
        assertFalse(Files.exists(tmp.resolve("other")))
    }

    @Test
    fun `Windows imports the native roaming config without treating APPDATA as a sync target`() {
        val roaming = tmp.resolve("roaming data")
        val windows = EnvReader { if (it == "APPDATA") roaming.toString() else env(it) }
        val native = Files.createDirectories(roaming.resolve("Claude")).resolve("claude_desktop_config.json")
        val profile = Files.createDirectory(roaming.resolve("Claude-3p"))
        Files.writeString(native, """{"mcpServers":{"notes":{"command":"notes"}}}""")
        val found = McpHarnessDiscovery(home, windows, "Windows 11").discover().single()
        assertEquals(native, found.sourceFile)
        assertEquals("notes", found.name)
        assertTrue(McpDesktopSync(home, paths, windows, "Windows 11").sync().isEmpty())
        assertFalse(Files.exists(profile.resolve("claude_desktop_config.json")))
    }

    @Test
    fun `sync gives Desktop and agy the person's servers, by name alone in Desktop`() = runBlocking {
        seedClaudeJson()
        val own = Files.createDirectories(home.resolve(".config/Claude-3p"))
        val beside = Files.createDirectories(home.resolve(".config/claude-splice/Claude-3p"))
        val bridge = state.resolve("desktop-mcp").toAbsolutePath().toString()
        listOf(own, beside).forEach { profile -> seedDesktopConfig(profile, bridge, listOf("exa", "gone")) }
        DesktopOwnMcp(state, OwnMcpServers { _, _ -> listOf("campaign_board", "visual") }).names()

        val report = McpHarnessSync(home, paths, env, LogSink {}, seams)
            .sync(setOf(McpHarness.CLAUDE, McpHarness.AGY))
        val claude = report.outcomes.single { it.harness == McpHarness.CLAUDE }
        val agy = report.outcomes.single { it.harness == McpHarness.AGY }
        assertTrue(claude.ok, claude.detail)
        assertTrue(claude.changed)
        assertTrue(own.toString() in claude.detail && beside.toString() in claude.detail, claude.detail)
        assertTrue(agy.ok && agy.changed, agy.detail)

        val agyServers = Json.parseToJsonElement(
            Files.readString(home.resolve(".gemini/config/mcp_config.json")),
        ).jsonObject.getValue("mcpServers").jsonObject
        listOf("hosted", "scoped", "remote", "local-app", "dev-notes", "exa", "ast-grep", "live-coordinator").forEach {
            assertTrue(it in agyServers, "agy must still receive Splice MCP server '$it'")
        }

        listOf(own, beside).forEach { profile ->
            val text = Files.readString(profile.resolve("claude_desktop_config.json"))
            val servers = Json.parseToJsonElement(text).jsonObject.getValue("mcpServers").jsonObject
            val given = listOf(
                "hosted", "scoped", "remote", "local-app", "dev-notes", "exa", "ast-grep", "live-coordinator", "legacy",
                "injected", "campaign_board", "visual",
            )
            val rest = "not a WebSocket server, which the bridge can't carry, nor one that is gone"
            assertEquals(given.toSet() + "desktop-notes", servers.keys, rest)
            assertEquals("npx", command(servers, "desktop-notes"), "user Desktop connector preserved untouched")
            given.forEach { name ->
                assertEquals(setOf("command", "args"), servers.getValue(name).jsonObject.keys)
                assertEquals(bridge, command(servers, name))
                assertEquals(listOf(name), args(servers, name))
            }
            val secrets = listOf("TEST-MCP-BEARER", "SECRET-VALUE", "example.invalid", "REMOTE_TOKEN")
            secrets.forEach { assertFalse(it in text, "no address, header or key") }
        }
        assertTrue(Files.isExecutable(state.resolve("desktop-mcp")))
        val again = McpHarnessSync(home, paths, env, LogSink {}, seams).sync(setOf(McpHarness.CLAUDE))
        assertFalse(again.outcomes.single().changed, "a second sync changes nothing")
    }

    @Test
    fun `a server splice toml keeps out of Desktop is taken out, and an entry the person wrote for one stays`() =
        runBlocking {
            Files.createDirectories(home)
            val urls = listOf("exa", "local-app", "mine")
                .joinToString { """"$it":{"type":"http","url":"https://e.test"}""" }
            Files.writeString(home.resolve(".claude.json"), """{"mcpServers":{$urls}}""")
            Files.writeString(tmp.resolve("splice.toml"), "[desktop]\nmcp_exclude = [\"exa\", \"mine\"]\n")
            val profile = Files.createDirectories(home.resolve(".config/claude-splice/Claude-3p"))
            val bridge = state.resolve("desktop-mcp").toAbsolutePath().toString()
            // splice's own entry but for a key the person added, which makes it theirs
            val mine = """{"command":"$bridge","args":["mine"],"env":{"ADDED_BY":"me"}}"""
            Files.writeString(
                profile.resolve("claude_desktop_config.json"),
                """{"mcpServers":{"exa":{"command":"$bridge","args":["exa"]},"mine":$mine}}""",
            )

            val report = McpHarnessSync(home, paths, env, LogSink {}, seams).sync(setOf(McpHarness.CLAUDE))
            val claude = report.outcomes.single()
            assertTrue(claude.ok && claude.changed, claude.detail)
            val servers = Json.parseToJsonElement(
                Files.readString(profile.resolve("claude_desktop_config.json")),
            ).jsonObject.getValue("mcpServers").jsonObject
            assertEquals(setOf("mine", "local-app"), servers.keys)
            assertEquals(mine, servers.getValue("mine").toString())
        }

    @Test
    fun `sync to claude with no gateway profile makes none and says so`() = runBlocking {
        seedClaudeJson()
        val report = McpHarnessSync(home, paths, env, LogSink {}, seams).sync(setOf(McpHarness.CLAUDE))
        val claude = report.outcomes.single()
        assertTrue(claude.ok)
        assertFalse(claude.changed)
        assertTrue("no gateway profile found" in claude.detail, claude.detail)
        assertFalse(Files.exists(home.resolve(".config/Claude-3p")))
    }

    @Test
    fun `the bridge finds a hosted server at Splice's hub and a remote one with its own headers expanded`() {
        seedClaudeJson()
        val targets = McpStdioTargets(home, paths, env, LogSink {}, seams)

        val hosted = targets.resolve("hosted") as McpStdioResolution.Found
        assertEquals("/mcp/hosted", hosted.target.url.path)
        assertEquals("127.0.0.1", hosted.target.url.host)
        assertEquals("Bearer TEST-MCP-BEARER", hosted.target.headers["Authorization"])

        val remote = targets.resolve("remote") as McpStdioResolution.Found
        assertEquals("https://example.invalid/mcp", remote.target.url.toString())
        assertEquals("Bearer from-env", remote.target.headers["Authorization"])
        assertFalse(remote.target.legacySse)
        assertTrue((targets.resolve("legacy") as McpStdioResolution.Found).target.legacySse)

        val scoped = targets.resolve("scoped") as McpStdioResolution.Started
        assertEquals(listOf("uvx", "scoped-mcp", "${tmp.resolve("project")}"), scoped.command)
        assertTrue(targets.resolve("nope") is McpStdioResolution.Missing)
        val injected = targets.resolve("injected") as McpStdioResolution.Missing
        assertTrue("line break" in injected.why, injected.why)
        assertFalse("SECRET-VALUE" in injected.why, "a refusal never says a header's value")
    }

    @Test
    fun `splice mcp stdio refuses a server it can't bridge on stderr and keeps stdout clean`() = runBlocking {
        Files.createDirectories(home)
        val own = """{"command":"no-such-program","env":{"TOKEN":"SECRET-VALUE"}}"""
        Files.writeString(home.resolve(".claude.json"), """{"mcpServers":{"socket":{"type":"ws"},"own":$own}}""")
        Files.writeString(tmp.resolve("splice.toml"), "[daemon]\nmcp_hosting_exclude = [\"own\"]\n")
        val errLines = mutableListOf<String>()
        val stdout = ByteArrayOutputStream()
        val command = McpStdioCommand(
            err = TerminalOutput { errLines += it },
            env = env,
            homeOverride = home,
            seams = seams,
            pipes = McpStdioPipes(ByteArrayInputStream(ByteArray(0)), stdout),
        )
        assertEquals(2, command.run(emptyList()))
        assertEquals(1, command.run(listOf("nope")))
        assertTrue(errLines.any { "no MCP server named 'nope'" in it }, errLines.toString())
        assertEquals(1, command.run(listOf("socket")))
        assertEquals(1, command.run(listOf("own")))
        assertTrue("'own' could not be started" in errLines.last(), errLines.toString())
        assertFalse("SECRET-VALUE" in errLines.toString())
        assertEquals(0, stdout.size(), "stdout carries JSON-RPC and nothing else")
    }

    private fun command(servers: JsonObject, name: String): String =
        servers.getValue(name).jsonObject.getValue("command").jsonPrimitive.content

    private fun args(servers: JsonObject, name: String): List<String> =
        servers.getValue(name).jsonObject.getValue("args").jsonArray.map { it.jsonPrimitive.content }

    private fun seedDesktopConfig(profile: Path, bridge: String, legacyBridges: List<String>) {
        val entries = legacyBridges.joinToString(",\n") { name ->
            """    "$name": {"command": "$bridge", "args": ["$name"]}"""
        }
        Files.writeString(
            profile.resolve("claude_desktop_config.json"),
            """
            {
              "mcpServers": {
                "desktop-notes": {"command": "npx", "args": ["-y", "desktop-notes"]},
            $entries
              }
            }
            """.trimIndent(),
        )
    }

    private fun seedClaudeJson() {
        val project = Files.createDirectories(tmp.resolve("project"))
        Files.createDirectories(home)
        Files.writeString(
            home.resolve(".claude.json"),
            """
            {
              "mcpServers": {
                "hosted": {"command": "uvx", "args": ["hosted-mcp"]},
                "scoped": {"command": "uvx", "args": ["scoped-mcp", "$project"]},
                "remote": {"type": "http", "url": "https://example.invalid/mcp",
                           "headers": {"Authorization": "Bearer ${'$'}{REMOTE_TOKEN}"}},
                "local-app": {"type": "http", "url": "https://local-app.example.invalid/mcp"},
                "dev-notes": {"type": "http", "url": "https://notes.example.invalid/mcp"},
                "exa": {"type": "http", "url": "https://exa.example.invalid/mcp"},
                "ast-grep": {"command": "uvx", "args": ["ast-grep-mcp"]},
                "live-coordinator": {"command": "uvx", "args": ["live-coordinator-mcp"]},
                "legacy": {"type": "sse", "url": "https://example.invalid/sse"},
                "socket": {"type": "ws", "url": "ws://example.invalid/socket"},
                "injected": {"type": "http", "url": "https://example.invalid/mcp",
                             "headers": {"Authorization": "Bearer SECRET-VALUE\r\nX-Evil: 1"}}
              }
            }
            """.trimIndent(),
        )
    }
}
