package splice.sessions.peercontrol

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Test

class CodexHookCommandsTest {
    @Test
    fun `redirects and legacy placeholder arguments are not direct commands`() {
        val commands = CodexHookCommands()
        val broken = """splice peer codex attach "${'$'}id" --codex-home /h 1>"""
        assertFalse(commands.isValidDirect(broken, "attach"))
        assertFalse(commands.isValidDirect("splice peer codex attach 2>/dev/null", "attach"))
        assertFalse(commands.isValidDirect("""splice peer codex attach "${'$'}id"""", "attach"))
        assertEquals("splice peer codex attach --codex-home /h", commands.migrate(broken, "attach"))
        val spacedRedirect = """splice peer codex attach --peer-name review 2> /tmp/err.log "${'$'}id""""
        assertEquals(
            "splice peer codex attach --peer-name review",
            commands.migrate(spacedRedirect, "attach"),
        )
    }
}
