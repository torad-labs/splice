// A clock set back between a session's last answer and its refusal stamps that answer later than the stop and the wake.
// Real conversation files through the real readers, because only the order of their lines tells which came first.
package splice.app.control.wake

import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import splice.app.control.TranscriptLimitEnding
import splice.client.transcript.TranscriptReader
import splice.core.util.EnvReader
import splice.core.util.LogSink
import splice.sessions.http.TranscriptRoots
import splice.storage.config.ConfigService
import splice.storage.config.StatePaths
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.StandardOpenOption
import java.time.Instant

private const val SECOND = 1_000L
private const val MINUTE = 60 * SECOND
private const val HOUR = 60 * MINUTE

/** Far enough from zero for a clock that is set back by hours. */
private const val DAY_ONE = 24 * HOUR

/** More refused tries than the check on a conversation's last messages can see past. */
private const val TRIES = 5

@OptIn(ExperimentalCoroutinesApi::class)
class SessionWakeClockTest {
    @TempDir
    lateinit var dir: Path

    /** Session "a", whose login reads as free all along, with its conversation in a file as its client writes it. */
    private inner class Talk(private val test: TestScope, name: String) {
        private val home = dir.resolve(name)
        private val file = Files.createDirectories(home.resolve("claude/projects/made-up")).resolve("a.jsonl")
        private var lines = 0
        private var met = 0
        var back = 0L
        val rig = WakeRig(home) { now() }

        init {
            val paths = StatePaths(baseOverride = home)
            val config = ConfigService(paths, envReader = EnvReader { null }, log = LogSink {})
            val roots = TranscriptRoots(vanilla = home.resolve("claude"))
            val reader = TranscriptReader()
            rig.reads = LimitTail(config, reader, roots, LogSink {})
            rig.untouched = TranscriptLimitEnding(config, reader, roots)
            rig.listed += WakeRig.session("a")
            rig.serving += "a"
        }

        private fun now(): Long = DAY_ONE + test.testScheduler.currentTime - back

        private fun write(type: String, message: String, more: String = "") {
            val at = Instant.ofEpochMilli(now())
            val line = """{"type":"$type","isSidechain":false,$more"message":$message,"timestamp":"$at"}"""
            Files.writeString(file, line + "\n", StandardOpenOption.CREATE, StandardOpenOption.APPEND)
        }

        private fun says(text: String) =
            """{"id":"msg_${lines++}","model":"made-up","content":[{"type":"text","text":"$text"}]}"""

        /** A message to the session, and what comes back some seconds later. */
        fun turn(answered: Boolean) {
            write("user", """{"role":"user","content":"Go on"}""")
            pass(5 * SECOND)
            if (answered) {
                write("assistant", says("On it."))
            } else {
                write("assistant", says("You've hit your limit"), """"error":"rate_limit","isApiErrorMessage":true,""")
            }
            pass(5 * SECOND)
        }

        fun pass(ms: Long) {
            test.advanceTimeBy(ms)
            test.runCurrent()
        }

        /** Time goes by, and every wake is a turn too. */
        fun later(ms: Long, answered: Boolean) = repeat((ms / (10 * SECOND)).toInt()) {
            pass(10 * SECOND)
            if (rig.woken.size > met) {
                met = rig.woken.size
                turn(answered)
            }
        }
    }

    @Test
    fun `an answer from before the clock was set back is none to the wake, however long others write`() = runTest {
        for (back in listOf(5 * MINUTE, 2 * HOUR)) {
            val talk = Talk(this, "$back")
            talk.turn(answered = true)
            talk.back = back
            repeat(TRIES) { talk.turn(answered = false) }
            val wake = talk.rig.wake(backgroundScope)
            wake.start()
            // its provider goes on refusing it, also once the clock has passed the time of that answer
            repeat(3 * 4) {
                talk.later(15 * MINUTE, answered = false)
                talk.turn(answered = false)
            }
            wake.stop()
            assertEquals(listOf("a"), talk.rig.woken, "set back by ${back / MINUTE} minutes")
        }
    }

    @Test
    fun `an answer to the wake makes the next stop a new one, also after the clock was set back`() = runTest {
        for (back in listOf(0L, 2 * HOUR)) {
            val talk = Talk(this, "$back")
            talk.turn(answered = true)
            talk.back = back
            repeat(TRIES) { talk.turn(answered = false) }
            val wake = talk.rig.wake(backgroundScope)
            wake.start()
            talk.later(30 * MINUTE, answered = true)
            assertEquals(listOf("a"), talk.rig.woken)
            talk.turn(answered = false)
            talk.later(30 * MINUTE, answered = false)
            wake.stop()
            assertEquals(listOf("a", "a"), talk.rig.woken, "set back by ${back / MINUTE} minutes")
        }
    }
}
