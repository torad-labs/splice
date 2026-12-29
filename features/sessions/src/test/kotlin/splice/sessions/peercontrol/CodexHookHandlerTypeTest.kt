// NEW: Dec 29, 2026 — a hooks.json handler Codex never runs as a command, though it carries Splice's command text.
package splice.sessions.peercontrol

import kotlinx.serialization.json.jsonPrimitive
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.nio.file.Files
import java.nio.file.Path

class CodexHookHandlerTypeTest {
    @TempDir
    lateinit var dir: Path

    @Test
    fun `a prompt handler does not stand in for the command hook and is kept`() {
        val codex = CodexHookRun(dir)
        val verbs = mapOf("SessionStart" to "attach", "UserPromptSubmit" to "attach", "SessionEnd" to "detach")
        val events = verbs.entries.joinToString(",") { (event, verb) ->
            """"$event": [{"hooks": [
                {"type": "prompt", "prompt": "mine", "command": "splice peer codex $verb", "timeout": 3}]}]"""
        }
        Files.writeString(codex.file, """{"hooks": {$events}}""")

        CodexPeerHooks().installOrMigrate(codex.file)

        for ((event, verb) in verbs) {
            assertEquals(listOf("peer codex $verb"), codex.run(event), event)
            val prompts = codex.handlers(event).mapNotNull { it["prompt"]?.jsonPrimitive?.content }
            assertEquals(listOf("mine"), prompts, event)
        }
    }
}
