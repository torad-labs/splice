// Oct 28: Splice ships by default with a predefined append system prompt the user can change, covering the gaps that
// make codex better at certain behaviors and GPT failures identified from transcripts, such as stopping before the
// work is fully done, or overchecking, over-testing and over-reading. Claude Code's own prompt stays: the shipped text is appended.
//
// The goal, as a person running a head sees it: a head on an OpenAI Responses provider that sets no prompt of its own
// gets splice's shipped instructions appended to Claude Code's; a prompt the person sets replaces the shipped one; an
// empty system_prompt turns it off; a head on any other dialect gets nothing it did not get before.
package splice.app

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import splice.app.head.ShippedStandingPrompts
import splice.core.prompt.ParagraphStrip
import splice.core.prompt.SystemPromptFileRead
import splice.core.prompt.SystemPromptLayers
import splice.core.prompt.SystemPromptMode
import splice.core.topology.Topology
import splice.topology.TopologyFindings
import splice.topology.TopologyLoader
import java.nio.file.Files
import java.nio.file.Path

class ShippedStandingPromptTest {

    @TempDir
    lateinit var tmp: Path

    @Test
    fun `a Responses head that sets no prompt gets splice's shipped instructions appended to Claude Code's`() {
        val resolved = resolve(topology(""), "gpt")

        assertEquals(SystemPromptMode.APPEND, resolved?.mode, "Claude Code's prompt stays; the shipped text is added")
        val text = resolved?.text.orEmpty()
        assertTrue(text.startsWith("# Working in Claude Code through splice"), text.take(200))
        val stopping = "ends when you send a message with no tool call"
        assertTrue(stopping in text, "it covers stopping before the work is done")
        assertTrue("replied \"keep going\"" in text, "it carries Codex's own test for ending a turn")
        assertTrue("Approval the user gave earlier" in text, "it covers asking again for what was approved")
        assertTrue("do not override standing authorization" in text, "it covers wrap_up go-ahead prompts")
        assertTrue("read only the lines you need" in text, "it covers reading more than the work needs")
        assertTrue("Do not poll" in text, "it covers checking again what has not changed")
        assertTrue(text.length in 3_000..5_000, "it stays a short core beside Claude Code's 30 KB: ${text.length}")
    }

    @Test
    fun `a strip key deletes Claude-only paragraphs and the shipped instructions are still appended`() {
        val layers = layers(topology("system_prompt_strip_file = \"gpt.strip\""), "gpt").resolve(null)

        assertEquals(listOf(SystemPromptMode.STRIP, SystemPromptMode.APPEND), layers.map { it.mode }, "strip first")
        assertEquals("head:gpt strip file:${tmp.resolve("gpt.strip")}", layers[0].source)
        assertTrue(layers[1].text.startsWith("# Working in Claude Code through splice"), "the shipped text, appended")
        val kept = ParagraphStrip(layers[0].text, "test").strip(CLAUDE_CODE)
        assertEquals(5, kept.removed, kept.text)
        assertEquals(KEPT, kept.text, "every other paragraph rides through byte-identically")
    }

    @Test
    fun `a strip key written on the provider serves its heads, and a head's own wins`() {
        val inherited = layers(topology(provider = "system_prompt_strip = \"^Do build original games\""), "gpt")
        assertEquals(listOf(SystemPromptMode.STRIP, SystemPromptMode.APPEND), inherited.resolve(null).map { it.mode })

        val own = topology(
            "system_prompt_strip = \"^You are Claude Code\"\nsystem_prompt = \"Keep every path absolute.\"",
            provider = "system_prompt_strip = \"^Do build original games\"",
        )
        val resolved = layers(own, "gpt").resolve(null)
        assertEquals("^You are Claude Code", resolved[0].text)
        assertEquals("Keep every path absolute.", resolved[1].text, "the head's own append, beside its own strip")
    }

    @Test
    fun `a head with no strip key sends the layers it sent before`() {
        assertEquals(listOf(SystemPromptMode.APPEND), layers(topology(""), "gpt").resolve(null).map { it.mode })
        assertEquals(emptyList<Any>(), layers(topology(""), "chat").resolve(null))
    }

    @Test
    fun `a strip key the head build would refuse refuses boot at the table that wrote it`() {
        val broken = topology(
            "system_prompt_strip = \"(unclosed\"",
            provider = "system_prompt_strip_file = \"gone.strip\"",
        )

        val findings = TopologyFindings.of(broken, stateBase = tmp, rosters = false, configDir = tmp)
            .filter { "system_prompt_strip" in it.path }

        assertEquals(
            listOf("heads.gpt.system_prompt_strip", "providers.openai.system_prompt_strip_file"),
            findings.map { it.path },
        )
        assertTrue(findings.none { "(unclosed" in it.message }, "a finding never repeats the operator's pattern")
    }

    private fun layers(topology: Topology, key: String): SystemPromptLayers {
        Files.writeString(tmp.resolve("gpt.strip"), STRIP)
        val head = topology.heads.getValue(key).let { it.servedOn(topology.providers.getValue(it.provider)) }
        val shipped = ShippedStandingPrompts().forProvider(topology.providers.getValue(head.provider))
        return SystemPromptLayers(
            head.systemPromptFor(key, tmp, shipped),
            strip = head.systemPromptStripFor(key, tmp, readFile = SystemPromptFileRead { Files.readString(it) }),
        )
    }

    @Test
    fun `a prompt the person sets replaces the shipped one`() {
        val resolved = resolve(topology("system_prompt = \"Keep every path absolute.\""), "gpt")

        assertEquals("Keep every path absolute.", resolved?.text)
        assertEquals("head:gpt append", resolved?.source)
    }

    @Test
    fun `an empty system_prompt turns the shipped instructions off`() {
        assertNull(resolve(topology("system_prompt = \"\""), "gpt"), "empty is the person saying no standing prompt")
    }

    @Test
    fun `a head on another dialect gets nothing it did not get before`() {
        assertNull(resolve(topology(""), "chat"), "the shipped text is the OpenAI Responses adapter's")
    }

    private fun resolve(topology: Topology, key: String) = topology.heads.getValue(key).let { head ->
        head.systemPromptFor(key, tmp, ShippedStandingPrompts().forProvider(topology.providers.getValue(head.provider)))
            .resolve()
    }

    private fun topology(gptPrompt: String = "", provider: String = ""): Topology = TopologyLoader.parse(
        """
        |[providers.openai]
        |dialect = "openai-responses"
        |base_url = "https://api.openai.example/v1"
        |auth = { kind = "api-key", env = "SYNTHETIC_OPENAI_KEY" }
        |$provider
        |[providers.local]
        |dialect = "openai-chat"
        |base_url = "http://127.0.0.1:11434/v1"
        |auth = { kind = "api-key", env = "SYNTHETIC_LOCAL_KEY" }
        |[heads.gpt]
        |provider = "openai"
        |port = 31401
        |discovery_prefix = "claude-gpt--"
        |pinned_model = "gpt-synthetic"
        |$gptPrompt
        |[heads.chat]
        |provider = "local"
        |port = 31402
        |discovery_prefix = "claude-chat--"
        |pinned_model = "chat-synthetic"
        """.trimMargin(),
    )
}

/** The five Claude-only paragraphs a GPT head strips from Claude Code 2.1.347's field (live capture, Dec 15, 2026). The
 *  Environment pattern names the model-family line, because a later Desktop paragraph also opens "# Environment" and
 *  carries the working directory. */
private val STRIP = """
    |# Claude-only paragraphs
    |^You are Claude Code, Anthropic's official CLI for Claude,
    |^IMPORTANT: Assist with authorized security testing
    |^For actions that are hard to reverse or outward-facing, confirm first
    |The most recent Claude models are the Claude 5 family
    |^Do build original games, games in a genre
""".trimMargin()

private val KEPT = """
    |# Harness
    | - Text inside <pasted_content> tags was pasted into the message by the user.
    |
    |# Environment
    |You have been invoked in the following environment:
    | - Primary working directory: /work
    |
    |<code_mode_orchestration>Batch calls in one exec.</code_mode_orchestration>
    |
    |Call `mcp__ccd_turn__update_plan` and `mcp__ccd_turn__wrap_up`. Parent session local_57c81651.
""".trimMargin()

private val CLAUDE_CODE = """
    |You are Claude Code, Anthropic's official CLI for Claude, running within the Claude Agent SDK.
    |You are an interactive agent.
    |
    |IMPORTANT: Assist with authorized security testing, defensive security, CTF challenges.
    |
    |# Harness
    | - Text inside <pasted_content> tags was pasted into the message by the user.
    |
    |For actions that are hard to reverse or outward-facing, confirm first unless durably authorized.
    |
    |# Environment
    | - The most recent Claude models are the Claude 5 family. Model IDs: 'claude-opus-5-5'.
    | - Fast mode for Claude Code switches the session to Claude Opus.
    |
    |Do build original games, games in a genre or with similar mechanics.
    |
    |# Environment
    |You have been invoked in the following environment:
    | - Primary working directory: /work
    |
    |<code_mode_orchestration>Batch calls in one exec.</code_mode_orchestration>
    |
    |Call `mcp__ccd_turn__update_plan` and `mcp__ccd_turn__wrap_up`. Parent session local_57c81651.
""".trimMargin()
