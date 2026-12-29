// Setup's closing block prints each next-step command with its description starting in one column.
package splice.setup.wizard

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import splice.core.terminal.CliPalette
import splice.core.terminal.ColorDepth
import splice.core.topology.Topology
import splice.core.util.EnvReader
import splice.daemonclient.gateway.GatewayReadiness
import splice.lifecycle.CapturedStdout
import splice.setup.TestHost

class SetupClosingBlockTest {
    @Test
    fun `every command in the closing block lines up its description`() {
        val log = CapturedStdout.of {
            SetupSignIn(
                HeadSignIn { true },
                EnvReader { null },
                TestHost.out,
                CliPalette(ColorDepth.NONE),
            ).printNextSteps(
                Topology(),
                GatewayReadiness(Topology(), null),
            )
        }
        val rows = listOf(
            "splice console" to "accounts, models and usage, in a browser",
            "splice doctor" to "anything wrong prints its fix",
        )
        val columns = rows.map { (command, purpose) ->
            val line = log.lines().single { it.trim().startsWith(command) && purpose in it }
            assertTrue(line.indexOf(purpose) > line.indexOf(command) + command.length, "no gap after $command: $line")
            line.indexOf(purpose)
        }
        assertEquals(1, columns.toSet().size, "the descriptions start in one column: $log")
    }
}
