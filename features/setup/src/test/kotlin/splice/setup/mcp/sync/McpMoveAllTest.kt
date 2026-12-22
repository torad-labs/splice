// NEW: Dec 22, 2026 — every app's MCP servers moved to Splice in one step, as the person meets it: `splice mcp move`,
// the question in `splice setup`, and the installer's offer.
package splice.setup.mcp.sync

import kotlinx.coroutines.runBlocking
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import splice.core.mcp.McpHarness
import splice.core.terminal.TerminalOutput
import splice.core.util.EnvReader
import splice.mcp.harness.CodexRpcSync
import splice.mcp.harness.CodexRpcSyncResult
import splice.mcp.harness.McpFrontCheck
import splice.mcp.harness.McpHarnessSyncSeams
import splice.setup.TestHost
import splice.setup.mcp.McpHarnessCli
import splice.setup.wizard.SetupMcpSync
import splice.setup.wizard.SetupPrompts
import splice.storage.config.StatePaths
import splice.storage.mcp.McpUserRegistry
import splice.terminal.ConfirmPrompt
import splice.terminal.MultiSelectOutcome
import splice.terminal.WizardFrame
import java.nio.file.Files
import java.nio.file.Path

class McpMoveAllTest(@param:TempDir private val tmp: Path) {
    private val home = tmp.resolve("home")
    private val state = tmp.resolve("state")
    private val claudeJson = home.resolve(".claude.json")
    private val agyFile = home.resolve(".gemini").resolve("config").resolve("mcp_config.json")
    private val codexFile = home.resolve(".codex").resolve("config.toml")
    private val env = EnvReader { key ->
        when (key) {
            "HOME" -> home.toString()
            "SPLICE_STATE_DIR" -> state.toString()
            else -> null
        }
    }
    private val seams = McpHarnessSyncSeams(
        osName = "Linux",
        frontLive = McpFrontCheck { _, _ -> false },
        codexRpc = CodexRpcSync { _, _ -> CodexRpcSyncResult.Offline },
        bearerOverride = { "TEST-BEARER" },
    )
    private val said = StringBuilder()

    @BeforeEach
    fun seed() {
        Files.createDirectories(agyFile.parent)
        Files.createDirectories(home.resolve(".gemini").resolve("antigravity-cli"))
        Files.createDirectories(codexFile.parent)
        Files.writeString(claudeJson, """{"mcpServers":{"ast-grep":{"command":"uvx","args":["ast-grep-server"]}}}""")
        Files.writeString(agyFile, """{"mcpServers":{"ide-only":{"command":"node","args":["ide.js"]}}}""")
        Files.writeString(codexFile, "[mcp_servers.codex-only]\nurl = \"https://codex-only.example/mcp\"\n")
    }

    @Test
    fun `splice mcp move takes in every app's servers and gives each app all of them`() = runBlocking {
        val claudeBefore = Files.readString(claudeJson)
        assertEquals(0, move())
        assertTrue("Moved 2 MCP server(s) into Splice." in said, said.toString())
        assertTrue("codex-only (from Codex)" in said, said.toString())

        val agy = Files.readString(agyFile)
        for (name in listOf("ast-grep", "codex-only", "ide-only")) assertTrue("\"$name\"" in agy, agy)
        val codex = Files.readString(codexFile)
        for (name in listOf("ast-grep", "codex-only", "ide-only")) assertTrue("[mcp_servers.$name]" in codex, codex)
        assertEquals(claudeBefore, Files.readString(claudeJson), "Claude Code's own file is left as it is")
        assertEquals(setOf(McpHarness.CLAUDE, McpHarness.AGY, McpHarness.CODEX), registry().read().harnesses)

        said.clear()
        assertEquals(0, move())
        assertTrue("Moved 0 MCP server(s) into Splice." in said, said.toString())
    }

    @Test
    fun `setup asks first, naming the servers and their apps, and a yes moves them all`() = runBlocking {
        val setup = SetupMcpSync(env, seams)
        val choice = checkNotNull(setup.offer(prompts(answer = true)))
        assertTrue("Move all your MCP servers to Splice" in said, said.toString())
        assertTrue("2 MCP servers from " in said && "Codex" in said, said.toString())
        assertFalse(Files.exists(registry().file), "nothing is written before the wizard applies its answers")

        assertEquals(0, setup.apply(choice, prompts(answer = null).frame).failed)
        assertEquals(setOf("codex-only", "ide-only"), registry().read().servers.keys)
        assertTrue("ast-grep" in Files.readString(agyFile))
    }

    @Test
    fun `Enter at the setup question moves nothing and goes on to picking apps`() = runBlocking {
        val agyBefore = Files.readString(agyFile)
        var asked = false
        val declined = prompts(answer = null).copy(
            pickMcpHarnesses = { _, _ ->
                asked = true
                MultiSelectOutcome.Chosen(emptyList())
            },
        )
        val choice = checkNotNull(SetupMcpSync(env, seams).offer(declined))
        assertTrue(asked)
        assertFalse(choice.active)
        assertEquals(agyBefore, Files.readString(agyFile))
    }

    @Test
    fun `the installer's offer moves on a yes, only says how without a terminal, and is silent once all is moved`() =
        runBlocking {
            val setup = SetupMcpSync(env, seams)
            assertTrue(setup.offerMove(prompts(answer = null, console = false), showOnly = true))
            assertTrue("run: splice mcp move" in said, said.toString())
            assertFalse(Files.exists(registry().file))

            said.clear()
            assertTrue(setup.offerMove(prompts(answer = null), showOnly = false))
            assertTrue("Left your MCP servers as they are" in said, said.toString())
            assertFalse(Files.exists(registry().file))

            assertTrue(setup.offerMove(prompts(answer = true), showOnly = false))
            assertTrue("codex-only" in Files.readString(agyFile))

            said.clear()
            assertTrue(setup.offerMove(prompts(answer = null), showOnly = false))
            assertEquals("", said.toString())
        }

    private suspend fun move(): Int = McpHarnessCli(
        out = TerminalOutput { said.appendLine(it) },
        err = TerminalOutput { said.appendLine(it) },
        env = env,
        seams = seams,
    ).run(listOf("move"))

    private fun registry() = McpUserRegistry(StatePaths(baseOverride = state, homeDir = home))

    /** [answer] is what the person types at each question; null is Enter, which takes the question's default. */
    private fun prompts(answer: Boolean?, console: Boolean = true): SetupPrompts = SetupPrompts(
        TestHost.err,
        frame = WizardFrame(
            out = said,
            ask = ConfirmPrompt { question, default ->
                said.appendLine(question)
                if (!console) error("must not prompt without a terminal")
                answer ?: default
            },
        ),
        hasConsole = { console },
    )
}
