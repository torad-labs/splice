// NEW: WizardFrame badge, outro, cancel-as-single-exit, confirm delegates (cli-wizard CW-5).
package splice.terminal

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import splice.core.terminal.DIM
import splice.core.terminal.RESET

class WizardFrameTest {
    @Test
    fun `cancel prints one dim line and answers true, the wizard's own ending`() {
        val buf = StringBuilder()
        val frame = WizardFrame(buf, ask = ConfirmPrompt { _, d -> d })
        frame.intro("t")
        frame.step("s")
        frame.note("n", listOf("x"))
        frame.confirm("q", true)
        frame.outro("o")
        assertTrue(frame.cancel("stopped"))
        assertEquals("$DIM" + "stopped$RESET\n", buf.toString().lines().last { it.isNotEmpty() } + "\n")
    }
}
