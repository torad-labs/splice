package splice.app.desktop

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

internal class DesktopGeminiContextInterruptTest : GeminiTransportFixture() {
    @Test
    fun `a correction supersedes a streamed summary without inviting Desktop to resubmit it`() = interrupt(true)

    @Test
    fun `a correction supersedes a collected summary without inviting Desktop to resubmit it`() = interrupt(false)

    private fun interrupt(stream: Boolean) = chat { desktop, agy ->
        agy.traceSessions()
        val first = desktop.send(listOf("Original"))
        assertEquals(listOf("Original"), agy.given(0))
        agy.says(0, 0, "Acknowledged")
        agy.ends(0, 1)
        assertEquals("Acknowledged", first.rest())
        val history = listOf("Original", "Acknowledged")
        val prompt = "CRITICAL: Respond with TEXT ONLY. Do NOT call any tools.\n\n" +
            "Your task is to create a detailed summary of the conversation so far.\n\n" +
            "REMINDER: Do NOT call any tools. Respond with plain text only — a <summary> block. " +
            "Tool calls will be rejected and you will fail the task."
        val summary = desktop.send(history + prompt, stream = stream)
        assertEquals(listOf(prompt), agy.given(1))
        val correction = desktop.send(history + "Check the other file")
        assertEquals(listOf("Check the other file"), agy.given(2))
        agy.says(2, 0, "Corrected")
        agy.ends(2, 1)
        assertEquals("Corrected", correction.rest())
        if (stream) assertTrue("summary" in summary.notice())
        assertEquals("", summary.rest())
        assertEquals(3, agy.owners().size)
        assertEquals(1, agy.cancellations())
        assertFalse("message_stop" in summary.terminals)
        if (stream) {
            assertEquals(listOf("error"), summary.terminals)
        } else {
            assertEquals(400, summary.status)
        }
        assertEquals("invalid_request_error", summary.kind)
        assertTrue("summary" in summary.failure)
    }
}
