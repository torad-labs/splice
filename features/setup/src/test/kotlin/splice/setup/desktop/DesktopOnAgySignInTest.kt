// The agy sign-in `splice desktop on` offers once Desktop is on splice, over the hooks the command runs with: it says
// the daemon restarted only after the machine's own restart did.
package splice.setup.desktop

import kotlinx.coroutines.runBlocking
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import splice.core.config.UserHome
import splice.core.terminal.TerminalOutput
import splice.core.util.EnvReader
import splice.daemonclient.DaemonRestart
import splice.lifecycle.seatd.SeatdRehearsal
import splice.sessions.command.hook.StreamTerminal
import splice.setup.wizard.SetupRecovery
import java.nio.file.Files
import java.nio.file.Path

private const val RESTARTED = "agy signed in and daemon restarted"

/** Answers as an agy signed in to no account does, and signs in at once when asked to. */
private const val SIGNED_OUT_AGY = """#!/bin/sh
[ "${'$'}2" = "--login" ] && exit 0
read l; echo '{"jsonrpc":"2.0","id":1,"error":{"code":-32000,"message":"Authentication required"}}'
read l
"""

class DesktopOnAgySignInTest(@param:TempDir private val home: Path) {
    private val env = EnvReader {
        mapOf("HOME" to home.toString(), "SPLICE_STATE_DIR" to home.resolve("state").toString())[it]
    }

    @Test
    fun `an agy sign-in restarts the daemon before it says so`() {
        var restarts = 0
        val said = signIn(
            DaemonRestart {
                restarts++
                true
            },
        )
        assertEquals(1, restarts, said)
        assertTrue(RESTARTED in said, said)
    }

    @Test
    fun `an agy sign-in whose restart fails says what is left to run`() {
        val said = signIn(DaemonRestart { false })
        assertFalse(RESTARTED in said, said)
        assertTrue("daemon restart failed; run `splice restart`" in said, said)
    }

    /** What the check printed, the person having chosen to sign in now. */
    private fun signIn(restart: DaemonRestart): String = UserHome.within(home) {
        val lines = mutableListOf<String>()
        val out = TerminalOutput { lines += it }
        val agy = Files.writeString(home.resolve("agy"), SIGNED_OUT_AGY)
        assertTrue(agy.toFile().setExecutable(true))
        val recovery = SetupRecovery(out, StreamTerminal { true }) { "1" }
        val hooks = DefaultDesktopHooks.create(env, out, recovery, SeatdRehearsal(env).installer(), restart)
        runBlocking { hooks.agyCheck.check(agy) }
        lines.joinToString("\n")
    }
}
