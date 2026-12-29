// NEW: Dec 29, 2026 — the migration of ~/.codex/hooks.json next to a person's own commands that mention Splice's.
package splice.sessions.peercontrol

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertInstanceOf
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.nio.file.Files
import java.nio.file.Path

class CodexHookOwnershipTest {
    @TempDir
    lateinit var dir: Path

    @Test
    fun `a person's own hook that names or also runs the attach still runs after the migration`() {
        val codex = CodexHookRun(dir)
        Files.writeString(codex.file, OWN_HOOKS)

        val outcome = CodexPeerHooks().installOrMigrate(codex.file)

        assertInstanceOf(CodexHooksOutcome.Written::class.java, outcome)
        assertEquals(listOf("peer codex attach"), codex.run("SessionStart"))
        assertEquals("peer codex attach\n", Files.readString(dir.resolve("log")), "the person's echo ran")
        codex.run("UserPromptSubmit")
        assertEquals("prompted\n", Files.readString(dir.resolve("prompts")), "the person's own step ran")
        assertEquals(CodexHooksOutcome.Current(codex.file), CodexPeerHooks().installOrMigrate(codex.file))
    }

    @Test
    fun `the hand-written wrappers become one direct call each`() {
        val codex = CodexHookRun(dir)
        Files.writeString(codex.file, WRAPPERS)

        CodexPeerHooks().installOrMigrate(codex.file)

        assertEquals(1, codex.handlers("SessionStart").size)
        assertEquals(listOf("peer codex attach --peer-name work"), codex.run("SessionStart"))
        assertEquals(1, codex.handlers("SessionEnd").size)
        assertEquals(listOf("peer codex detach"), codex.run("SessionEnd"))
    }
}

private val OWN_HOOKS = """
    {"hooks": {
      "SessionStart": [{"hooks": [
        {"type": "command", "command": "echo 'peer codex attach' >> log"}
      ]}],
      "UserPromptSubmit": [{"hooks": [
        {"type": "command", "command": "echo prompted >> prompts; splice peer codex attach"}
      ]}]
    }}
""".trimIndent()

private val WRAPPERS = """
    {"hooks": {
      "SessionStart": [{"hooks": [
        {
          "type": "command",
          "command": "sh -c 'id=${'$'}(cat | jq -r .session_id); splice peer codex attach --peer-name work \"${'$'}id\" || exit 1'"
        }
      ]}],
      "SessionEnd": [{"hooks": [
        {"type": "command", "command": "splice peer codex detach 2>/dev/null || true"}
      ]}]
    }}
""".trimIndent()
