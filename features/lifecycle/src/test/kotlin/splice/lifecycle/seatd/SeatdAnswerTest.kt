package splice.lifecycle.seatd

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.nio.file.Files
import java.nio.file.Path

class SeatdAnswerTest(@param:TempDir private val tmp: Path) {
    @Test
    fun `a seatd whose build lists what it can do is read from that list, with no daemon running`() {
        val answer = ask(
            """{"ok":true,"command":"version","result":{"version":"0.1.1","commit":"abc1234","protocol":1,""" +
                """"capabilities":["seat-lifecycle","seat-status","pipe-seats","pipe-control"],""" +
                """"daemon":{"reachable":false,"reason":"no socket","version":null,"protocol":null}}}""",
        )

        assertNull(answer?.daemonCapabilities)
        assertEquals("0.1.1", answer?.version)
        assertEquals("abc1234", answer?.commit)
        assertEquals(1, answer?.protocol)
        assertEquals(emptyList<String>(), answer?.lacking())
    }

    @Test
    fun `an older seatd is read from its running daemon, and what splice uses that it lacks is named`() {
        val answer = ask(
            """{"ok":true,"result":{"version":"0.1.0","commit":"9b4852b","protocol":1,"daemon":{"reachable":true,""" +
                """"protocolVersion":1,"capabilities":["seat-lifecycle","seat-status","pipe-seats"]}}}""",
        )

        assertEquals("0.1.0", answer?.version)
        assertEquals(listOf("pipe-control"), answer?.lacking())
    }

    @Test
    fun `a daemon older than its program is told by what each can do, whatever version they give`() {
        val old = """["seat-lifecycle","seat-status","pipe-seats","pipe-control"]"""
        val new = old.replace("]", ""","managed-launch-restore-v1"]""")

        // A 0.2.0 daemon names no version, and a build of seatd's main branch keeps the last release's.
        fun said(has: String, daemon: String) = ask(
            """{"ok":true,"result":{"version":"0.2.0","capabilities":$has,"daemon":$daemon}}""",
        )?.daemonBehind

        assertEquals(false, said(old, """{"reachable":true,"version":null,"capabilities":$old}"""))
        assertEquals(false, said(new, """{"reachable":false,"version":null}"""))
        assertEquals(true, said(new, """{"reachable":true,"version":null,"capabilities":$old}"""))
        assertEquals(false, said(new, """{"reachable":true,"version":"0.2.0","capabilities":$new}"""))
    }

    @Test
    fun `a seatd that lists nothing and has no daemon running is not judged`() {
        val answer = ask(
            """{"ok":true,"result":{"version":"0.1.0","commit":null,"protocol":1,""" +
                """"daemon":{"reachable":false,"reason":"no socket","version":null,"protocol":null}}}""",
        )

        assertEquals("0.1.0", answer?.version)
        assertNull(answer?.commit)
        assertNull(answer?.capabilities)
        assertEquals(emptyList<String>(), answer?.lacking())
    }

    @Test
    fun `a program that does not answer as seatd does gives no answer`() {
        assertNull(ask("usage: seatd [-n fd] [-u user]"))
        assertNull(ask("""{"ok":false,"error":"unknown command"}"""))
        assertNull(SeatdAsk().ask(tmp.resolve("no-such-seatd")))
    }

    /** A program that says [said] to `version --json`, asked the way splice asks a seatd. */
    private fun ask(said: String): SeatdAnswer? {
        val answerFile = Files.writeString(tmp.resolve("answer.json"), said)
        val seatd = tmp.resolve("seatd")
        Files.writeString(seatd, "#!/bin/sh\n[ \"\$1 \$2\" = \"version --json\" ] && cat '$answerFile'\n")
        seatd.toFile().setExecutable(true)
        return SeatdAsk().ask(seatd)
    }
}
