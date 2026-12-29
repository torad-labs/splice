package splice.setup.mcp.sync

import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import splice.core.config.UserHome
import splice.core.mcp.McpHarness
import splice.core.mcp.McpImportSource
import splice.core.mcp.McpServerSpec
import splice.core.terminal.TerminalOutput
import splice.core.util.EnvReader
import splice.mcp.harness.CodexRpcSync
import splice.mcp.harness.CodexRpcSyncResult
import splice.mcp.harness.McpFrontCheck
import splice.mcp.harness.McpHarnessCliArgs
import splice.mcp.harness.McpHarnessDiscovery
import splice.mcp.harness.McpHarnessSyncSeams
import splice.sessions.peercontrol.CodexPeerHooks
import splice.setup.TestHost
import splice.setup.capability.CapabilityLook
import splice.setup.mcp.McpHarnessCli
import splice.storage.config.StatePaths
import splice.storage.mcp.FileMcpRootsVerdicts
import splice.storage.mcp.McpUserRegistry
import java.nio.file.Files
import java.nio.file.Path

class McpHarnessSyncTest {
    @TempDir
    lateinit var tmp: Path

    @Test
    fun `discovery reads claude, agy, and codex while skipping disabled and circular splice entries`() {
        val home = seedDiscoveryFixtures(tmp.resolve("home"))
        val discovery = McpHarnessDiscovery(home, EnvReader { null }, osName = "Linux")
        val found = discovery.discover().associateBy { "${it.source.wire}:${it.name}" }

        assertTrue("claude-code:dev-notes" in found)
        assertTrue("claude-code:ast-grep" in found)
        assertTrue("agy:team-fleet" in found)
        assertTrue("agy:local-app" in found, "non-splice loopback port must not be skipped")
        assertFalse("agy:off-server" in found)
        assertFalse("agy:loopback-hosted" in found)
        assertFalse("agy:ipv6-hosted" in found)
        assertFalse("agy:splice-peers" in found, "splice-peers must be skipped during JSON discovery")
        assertTrue("codex:hotswan" in found)
        assertTrue("codex:docs" in found)
        assertFalse("codex:disabled_one" in found)
        assertEquals(setOf(McpHarness.CLAUDE, McpHarness.AGY, McpHarness.CODEX), discovery.detectedHarnesses())
        // the comment in Codex's file that names a splice address is no server
        assertEquals(setOf(McpHarness.AGY), syncedAsDoctorReads(home))
    }

    @Test
    fun `status finds the Codex profile where hooks install under the injected HOME`() = runBlocking {
        val home = tmp.resolve("local home")
        val vars = mutableMapOf(
            "HOME" to home.toString(),
            "SPLICE_STATE_DIR" to tmp.resolve("state").toString(),
            "CODEX_HOME" to "  ",
        )
        val env = EnvReader { vars[it] }
        val hooks = CodexPeerHooks()
        for ((name, profile) in listOf("first" to home.resolve(".codex"), "second" to tmp.resolve("other home"))) {
            if (name == "second") vars["CODEX_HOME"] = profile.toString()
            Files.createDirectories(profile)
            Files.writeString(profile.resolve("config.toml"), "[mcp_servers.$name]\ncommand = \"node\"\n")
            hooks.installOrMigrate(hooks.hooksFile(home, env))
            assertTrue("splice peer codex attach" in Files.readString(profile.resolve("hooks.json")))
            val lines = mutableListOf<String>()
            val cli = McpHarnessCli(out = TerminalOutput { lines += it }, env = env, err = TestHost.err)
            assertEquals(0, cli.run(listOf("status", "--json")))
            assertTrue("\"$name\"" in lines.single())
            if (name == "second") assertFalse("\"first\"" in lines.single())
        }
    }

    @Test
    fun `a Gemini CLI home is not agy, and agy on PATH or its own folder is`() {
        val home = tmp.resolve("gemini-cli-home")
        val gemini = Files.createDirectories(home.resolve(".gemini").resolve("config")).parent
        Files.writeString(gemini.resolve("settings.json"), "{}")
        Files.writeString(gemini.resolve("config").resolve("mcp_config.json"), """{"mcpServers":{}}""")
        val bare = McpHarnessDiscovery(home, EnvReader { null }, osName = "Linux")
        assertFalse(McpHarness.AGY in bare.detectedHarnesses(), "~/.gemini alone is Gemini CLI's, not agy")

        val bin = Files.createDirectories(tmp.resolve("bin"))
        val agy = Files.writeString(bin.resolve("agy"), "#!/bin/sh\n")
        assertTrue(agy.toFile().setExecutable(true))
        val onPath = EnvReader { if (it == "PATH") bin.toString() else null }
        assertTrue(McpHarness.AGY in McpHarnessDiscovery(home, onPath, osName = "Linux").detectedHarnesses())

        Files.createDirectories(gemini.resolve("antigravity"))
        assertTrue(McpHarness.AGY in bare.detectedHarnesses())
    }

    @Test
    fun `sync honors daemon mcp_share false and leaves stdio unhosted`() = runBlocking {
        val home = seedSyncFixtures(tmp.resolve("home-noshare"))
        val state = tmp.resolve("state-noshare")
        val cfgDir = home.resolve(".config").resolve("splice")
        Files.createDirectories(cfgDir)
        Files.writeString(cfgDir.resolve("splice.toml"), "[daemon]\nmcp_share = false\n")

        val env = EnvReader { key ->
            when (key) {
                "SPLICE_STATE_DIR" -> state.toString()
                "SPLICE_CONFIG" -> cfgDir.resolve("splice.toml").toString()
                else -> null
            }
        }
        val seams = McpHarnessSyncSeams(
            osName = "Linux",
            frontLive = McpFrontCheck { _, _ -> false },
            codexRpc = CodexRpcSync { _, _ -> CodexRpcSyncResult.Offline },
            bearerOverride = { "TEST-BEARER" },
        )
        val report = McpHarnessSync(home, StatePaths(baseOverride = state, homeDir = home), env, {}, seams)
            .sync(setOf(McpHarness.AGY))
        assertEquals(0, report.hostedCount)
        val agyDoc = Json.parseToJsonElement(
            Files.readString(home.resolve(".gemini").resolve("config").resolve("mcp_config.json")),
        ).jsonObject.getValue("mcpServers").jsonObject
        assertEquals("uvx", agyDoc.getValue("ast-grep").jsonObject.getValue("command").jsonPrimitive.content)
    }

    @Test
    fun `sync writes hosted splice endpoints and http servers to agy and codex while preserving existing entries`() =
        runBlocking {
            val home = seedSyncFixtures(tmp.resolve("home"))
            val state = tmp.resolve("state")
            val paths = StatePaths(baseOverride = state, homeDir = home)
            val env = EnvReader { key -> if (key == "SPLICE_STATE_DIR") state.toString() else null }
            val seams = McpHarnessSyncSeams(
                osName = "Linux",
                frontLive = McpFrontCheck { _, _ -> false },
                codexRpc = CodexRpcSync { _, _ -> CodexRpcSyncResult.Offline },
                bearerOverride = { "TEST-MCP-BEARER" },
            )

            val outLines = mutableListOf<String>()
            val errLines = mutableListOf<String>()
            val cli = McpHarnessCli(
                out = TerminalOutput { outLines += it },
                err = TerminalOutput { errLines += it },
                env = env,
                homeOverride = home,
                seams = seams,
            )

            val exit = cli.run(listOf("sync", "--import", "--to", "all"))
            assertEquals(0, exit, "stderr=$errLines stdout=$outLines")
            assertSyncedConfigs(home, paths)
            assertEquals(setOf(McpHarness.AGY, McpHarness.CODEX), syncedAsDoctorReads(home))
            assertStatusRedactsSecrets(home, env, seams)
        }

    @Test
    fun `sync honors mcp-roots-bound, propagates rpc changed flag, and cli fails closed on bad registry`() =
        runBlocking {
            val home = seedSyncFixtures(tmp.resolve("home-roots"))
            val state = tmp.resolve("state-roots")
            Files.createDirectories(state)
            FileMcpRootsVerdicts(state.resolve("mcp-roots-bound"))
                .record(McpServerSpec("ast-grep", "uvx", listOf("ast-grep-server"), emptyMap()))
            val paths = StatePaths(baseOverride = state, homeDir = home)
            val env = EnvReader { key -> if (key == "SPLICE_STATE_DIR") state.toString() else null }
            val seams = McpHarnessSyncSeams(
                osName = "Linux",
                frontLive = McpFrontCheck { _, _ -> false },
                codexRpc = CodexRpcSync { _, _ -> CodexRpcSyncResult.Synced() },
                bearerOverride = { "TEST-BEARER" },
            )
            val report = McpHarnessSync(home, paths, env, {}, seams).sync(setOf(McpHarness.AGY, McpHarness.CODEX))
            assertEquals(0, report.hostedCount, "roots-bound stdio server must stay per-session")
            val codexOutcome = report.outcomes.first { it.harness == McpHarness.CODEX }
            assertFalse(codexOutcome.changed)

            Files.writeString(McpUserRegistry(paths).file, "{corrupted")
            val errLines = mutableListOf<String>()
            val cli = McpHarnessCli(
                out = TerminalOutput {},
                err = TerminalOutput { errLines += it },
                env = env,
                homeOverride = home,
                seams = seams,
            )
            assertEquals(1, cli.run(listOf("import")))
            assertEquals("{corrupted", Files.readString(McpUserRegistry(paths).file))
            assertTrue(errLines.any { "Could not update Splice MCP registry" in it })
            assertEquals(null, McpHarnessCliArgs().parseSync(listOf("--yes")))
        }

    /** The harnesses `splice doctor` and an upgrade say are synced with Splice MCP. */
    private fun syncedAsDoctorReads(home: Path): Set<McpHarness> = UserHome.within(home) {
        val vars = mapOf("HOME" to home.toString(), "SPLICE_STATE_DIR" to tmp.resolve("state").toString())
        CapabilityLook(EnvReader(vars::get), osName = "Linux").read(topology = null).harness.synced
    }

    private fun seedDiscoveryFixtures(home: Path): Path {
        Files.createDirectories(home.resolve(".gemini").resolve("config"))
        Files.createDirectories(home.resolve(".gemini").resolve("antigravity-cli"))
        Files.createDirectories(home.resolve(".codex"))
        Files.writeString(
            home.resolve(".claude.json"),
            """{"mcpServers":{"dev-notes":{"type":"http","url":"https://mcp.example.invalid/mcp",""" +
                """"headers":{"Authorization":"Bearer B"}},"ast-grep":{"command":"uvx","args":["ast-grep-server"]}}}""",
        )
        Files.writeString(
            home.resolve(".gemini").resolve("config").resolve("mcp_config.json"),
            """{"mcpServers":{"team-fleet":{"command":"node","args":["/opt/fleet.mjs"],"disabled":false},""" +
                """"local-app":{"serverUrl":"http://127.0.0.1:7740/mcp"},""" +
                """"off-server":{"serverUrl":"https://off.example/mcp","disabled":true},""" +
                """"ipv6-hosted":{"serverUrl":"http://[::1]:3096/mcp/ast-grep"},""" +
                """"splice-peers":{"command":"/usr/local/bin/splice","args":["peer","mcp"]},""" +
                """"loopback-hosted":{"serverUrl":"http://127.0.0.1:3096/mcp/ast-grep",""" +
                """"headers":{"Authorization":"Bearer K","x-splice-head":"agy"}}}}""",
        )
        Files.writeString(
            home.resolve(".codex").resolve("config.toml"),
            """
            model = "gpt-5"
            # was http://127.0.0.1:3096/mcp/docs
            [mcp_servers.hotswan]
            command = "node"
            args = ["/opt/hotswan.js"]
            [mcp_servers.docs]
            url = "https://developers.openai.com/mcp"
            http_headers = { Authorization = "Bearer D" }
            [mcp_servers.disabled_one]
            enabled = false
            url = "https://nope.example/mcp"
            """.trimIndent(),
        )
        return home
    }

    private fun seedSyncFixtures(home: Path): Path {
        Files.createDirectories(home.resolve(".gemini").resolve("config"))
        Files.createDirectories(home.resolve(".gemini").resolve("antigravity-cli"))
        Files.createDirectories(home.resolve(".codex"))
        Files.writeString(
            home.resolve(".claude.json"),
            """{"mcpServers":{"dev-notes":{"type":"http","url":"https://mcp.example.invalid/mcp",""" +
                """"headers":{"Authorization":"Bearer BRAIN"}},""" +
                """"ast-grep":{"command":"uvx","args":["ast-grep-server"]}}}""",
        )
        Files.writeString(
            home.resolve(".gemini").resolve("config").resolve("mcp_config.json"),
            """{"mcpServers":{"ide-only":{"command":"node","args":["ide.js"]}}}""",
        )
        Files.writeString(
            home.resolve(".codex").resolve("config.toml"),
            """
            model = "o3"

            [mcp_servers.codex-only]
            url = "https://codex-only.example/mcp"
            """.trimIndent(),
        )
        return home
    }

    private fun assertSyncedConfigs(home: Path, paths: StatePaths) {
        val agyDoc = Json.parseToJsonElement(
            Files.readString(home.resolve(".gemini").resolve("config").resolve("mcp_config.json")),
        ).jsonObject.getValue("mcpServers").jsonObject
        assertTrue("ide-only" in agyDoc, "existing agy server preserved")
        val notesUrl = agyDoc.getValue("dev-notes").jsonObject.getValue("serverUrl").jsonPrimitive.content
        assertEquals("http://127.0.0.1:3096/mcp/compact/dev-notes", notesUrl)
        val astGrep = agyDoc.getValue("ast-grep").jsonObject
        assertEquals("http://127.0.0.1:3096/mcp/compact/ast-grep", astGrep.getValue("serverUrl").jsonPrimitive.content)
        val astAuth = astGrep.getValue("headers").jsonObject.getValue("Authorization").jsonPrimitive.content
        assertEquals("Bearer TEST-MCP-BEARER", astAuth)
        val agyPeers = agyDoc.getValue("splice-peers").jsonObject
        assertTrue(agyPeers.getValue("command").jsonPrimitive.content.endsWith("splice"))
        assertEquals("""["peer","mcp"]""", agyPeers.getValue("args").toString())

        val codexText = Files.readString(home.resolve(".codex").resolve("config.toml"))
        assertTrue("""model = "o3"""" in codexText, codexText)
        assertTrue("[mcp_servers.codex-only]" in codexText, codexText)
        assertTrue("""url = "http://127.0.0.1:3096/mcp/ast-grep"""" in codexText, codexText)
        assertTrue("""url = "https://mcp.example.invalid/mcp"""" in codexText, codexText)

        val snapshot = McpUserRegistry(paths).read()
        assertEquals(setOf(McpHarness.CLAUDE, McpHarness.AGY, McpHarness.CODEX), snapshot.harnesses)
        assertTrue("codex-only" in snapshot.servers, "codex-only was imported into Splice MCP")
        assertEquals(McpImportSource.CODEX, snapshot.servers.getValue("codex-only").source)
    }

    private suspend fun assertStatusRedactsSecrets(home: Path, env: EnvReader, seams: McpHarnessSyncSeams) {
        val statusLines = mutableListOf<String>()
        val statusCli = McpHarnessCli(
            out = TerminalOutput { statusLines += it },
            err = TerminalOutput {},
            env = env,
            homeOverride = home,
            seams = seams,
        )
        assertEquals(0, statusCli.run(listOf("status", "--json")))
        val joined = statusLines.joinToString("\n")
        val statusJson = Json.parseToJsonElement(joined).jsonObject
        assertTrue(statusJson["connected_harnesses"].toString().contains("agy"))
        assertFalse(joined.contains("TEST-MCP-BEARER"))
        assertFalse(joined.contains("Bearer BRAIN"))
    }
}
