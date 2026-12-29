// NEW: WizardFrame badge, outro, cancel-as-single-exit, confirm delegates (cli-wizard CW-5).
package splice.terminal

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import splice.core.terminal.DIM
import splice.core.terminal.RESET

class WizardFrameTest {
    @Test
    fun `cancel prints one dim line and answers true, the wizard's own ending`() {
        val buf = StringBuilder()
        val asked = mutableListOf<Pair<String, Boolean>>()
        val frame = WizardFrame(buf) { question, default -> !default.also { asked += question to it } }
        assertFalse(frame.confirm("Install?", default = true), "the prompt's own answer, not the default")
        assertEquals(listOf("Install?" to true), asked)
        assertTrue(frame.cancel("stopped"))
        assertEquals("$DIM" + "stopped$RESET\n", buf.toString())
    }
}
