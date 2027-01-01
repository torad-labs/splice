package splice.app.desktop

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.ValueSource
import java.nio.file.Files

private const val SPENT = "\n⚠ Individual quota reached. Please upgrade your subscription to increase your limits. " +
    "Resets in 38m25s.\n"

internal class DesktopGeminiQuotaTest : GeminiTransportFixture() {
    @ParameterizedTest
    @ValueSource(booleans = [true, false])
    fun `the quota notice followed by a clean ACP stop is a limit and the user can try again`(stream: Boolean) =
        chat { desktop, agy ->
            val request = listOf("No tools. Reply only READY.")
            val reply = desktop.send(request, stream = stream)
            agy.says(0, 0, SPENT)
            agy.ends(0, 1)
            assertEquals("", reply.rest())
            assertTrue("38m25s" in reply.failure, reply.failure)
            if (stream) {
                assertEquals(listOf("error"), reply.terminals)
            } else {
                assertEquals(400, reply.status)
            }
            val owners = agy.program.resolveSibling("owners")
            assertEquals(1, Files.readAllLines(owners).size)
            agy.archiveFirstPrompt()
            for (line in listOf("line.0.0", "line.0.1")) {
                Files.move(agy.program.resolveSibling(line), agy.program.resolveSibling("old-$line"))
            }
            val retry = desktop.send(request)
            assertEquals(request, agy.given(0))
            agy.says(0, 0, "READY")
            agy.ends(0, 1)
            assertEquals("READY", retry.rest())
            assertEquals(2, Files.readAllLines(owners).size)
            assertEquals(listOf("message_stop"), retry.terminals)
        }

    @Test
    fun `a quota warning cannot confirm that Gemini read a phone correction`() = chat { desktop, agy ->
        val request = listOf("Wait for both reviews")
        val reply = desktop.send(request)
        assertEquals(request, agy.given(0))
        val phone = SignedPhone(tempDir, desktop.gemini)
        phone.hand("next")
        phone.hand("now")
        assertEquals(listOf(phone.text), agy.given(1))
        agy.says(1, 0, SPENT)
        agy.ends(1, 1)
        assertEquals("", reply.rest())
        phone.unconfirmed()
        assertTrue("38m25s" in reply.failure, reply.failure)
    }

    @Test
    fun `a split warning is still a limit`() = chat { desktop, agy ->
        val reply = desktop.send(listOf("Check my build"))
        agy.says(0, 0, SPENT.take(10))
        agy.says(0, 1, SPENT.drop(10))
        agy.ends(0, 2)
        assertEquals("", reply.rest())
        assertTrue("38m25s" in reply.failure, reply.failure)
    }

    @Test
    fun `a warning quoted in an answer is still part of that answer`() = chat { desktop, agy ->
        val reply = desktop.send(listOf("Explain that warning"))
        agy.says(0, 0, SPENT)
        agy.says(0, 1, "That is the warning in the log.")
        agy.ends(0, 2)
        assertEquals(SPENT + "That is the warning in the log.", reply.rest())
        assertEquals(listOf("message_stop"), reply.terminals)
    }

    @Test
    fun `a spent quota on the continuation preserves the partial answer without claiming success`() =
        chat { desktop, agy ->
            val reply = desktop.send(listOf("Check the release"))
            val partial = "Let me look. "
            agy.says(0, 0, partial)
            assertEquals(partial, reply.until(partial.length))
            agy.givesUp(0, 1, "A response attempt was discarded due to a generation error")
            agy.says(1, 0, SPENT)
            agy.ends(1, 1)
            assertEquals(partial, reply.rest())
            assertEquals(listOf("error"), reply.terminals)
            assertTrue("38m25s" in reply.failure, reply.failure)
        }

    @ParameterizedTest
    @ValueSource(ints = [0, 10, 1000])
    fun `a natural quota stop crossing a second correction cannot confirm the first`(split: Int) =
        chat { desktop, agy ->
            val request = listOf("Check the release")
            val reply = desktop.send(request)
            assertEquals(request, agy.given(0))
            val phone = SignedPhone(tempDir, desktop.gemini)
            phone.hand("now")
            assertEquals(listOf(phone.text), agy.given(1))
            if (split > 0) agy.says(1, 0, SPENT.take(split))
            agy.beforeConfirmation(turn = 1, line = if (split > 0) 1 else 0)
            agy.cancelReply("""{"stopReason":"end_turn"}""", SPENT.drop(split).ifEmpty { null })
            phone.hand("now", "second")
            assertEquals(listOf(phone.text), agy.given(2))
            agy.says(2, 0, "Confirmed second")
            agy.ends(2, 1)
            assertEquals("Confirmed second", reply.rest())
            phone.unconfirmed()
        }
}
