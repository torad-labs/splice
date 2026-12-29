package splice.app.control.wake

import kotlinx.coroutines.test.runTest
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Test
import splice.sessions.peercontrol.SeatdCommandRunner
import splice.sessions.peercontrol.SeatdExecResult

class SeatdWakeSenderTest {
    private val asked = mutableListOf<List<String>>()

    private fun sender(exit: Int, stdout: String, stderr: String = "") =
        SeatdWakeSender(
            SeatdCommandRunner { args, _ ->
                asked += args
                SeatdExecResult(exit, stdout, stderr)
            },
        )

    @Test
    fun `a held session names its seat`() = runTest {
        val seat = sender(0, """{"ok":true,"result":{"seat":"work-1","inbox":true,"sessionId":"s1"}}""").seat("s1")
        assertEquals(Seat.Found("work-1"), seat)
        assertEquals(listOf(listOf("--json", "resolve", "--session", "s1")), asked)
    }

    @Test
    fun `a refusal is about the session, and silence is not`() = runTest {
        val refused = """{"ok":false,"result":{"refused":"session-not-held"},"error":"no seat holds this session"}"""
        assertEquals(Seat.None("no seat holds this session"), sender(3, refused).seat("s1"))
        assertEquals(Seat.Unknown("connect: refused"), sender(4, "", "connect: refused\n").seat("s1"))
    }

    @Test
    fun `a wake goes to the seat's inbox once under its key, as a program's message`() = runTest {
        assertEquals(WakeAnswer.Taken, sender(0, """{"ok":true}""").send("work-1", "key-1", "Continue."))
        assertEquals(
            listOf("--json", "inbox", "send", "work-1", "--id", "key-1", "--from", "splice", "--program", "Continue."),
            asked.single(),
        )
    }

    @Test
    fun `only the inbox's own refusal says that nothing was typed`() = runTest {
        suspend fun sent(exit: Int, stdout: String, stderr: String = "") =
            sender(exit, stdout, stderr).send("work-1", "key-1", "Continue.")
        val refused = """{"ok":false,"error":"REFUSED","reason":"store-failed"}"""
        assertEquals(WakeAnswer.Refused("store-failed"), sent(4, refused))
        assertEquals(WakeAnswer.Unsure("seat-gone"), sent(5, """{"ok":false,"error":"REFUSED","reason":"seat-gone"}"""))
        val closed = """{"ok":false,"error":"UNREACHABLE","reason":"inbox closed before answering"}"""
        assertEquals(WakeAnswer.Unsure("inbox closed before answering"), sent(4, closed))
        assertEquals(WakeAnswer.Unsure("seatd timed out"), sent(-1, "", "seatd timed out"))
    }
}
