// The wake as the daemon builds it, from start to finish: a registration and a conversation on disk in the client's own
// shape, the real registry, reader, configuration and process runner. Only seatd is a stand-in, a program on the PATH
// that writes down how it was called. Every text here is made up.
package splice.app.control.wake

import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import splice.app.control.FixturePorts
import splice.app.control.mount.SessionsWiring
import splice.core.config.KnobWords
import splice.core.config.UserHome
import splice.core.util.EnvReader
import splice.core.util.LogSink
import splice.sessions.registry.RouteOfPid
import splice.sessions.registry.SessionRegistry
import splice.sessions.registry.SessionRoute
import splice.storage.config.ConfigService
import splice.storage.config.StatePaths
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.StandardOpenOption
import java.time.Instant

private const val SESSION = "11111111-2222-4333-8444-555555555555"

// why: a cold JVM on a loaded worker starts two stand-in processes well inside this.
private const val ARRIVAL_MS = 60_000L
private const val LOOK_MS = 50L

// More lines than the 2 MiB a start used to read back.
private const val OTHER_SESSIONS = 20_000

// why: nothing says a wake was not sent, so this waits past the point where the first start sent its own.
private const val QUIET_MS = 5_000L

class SessionWakeWiringTest {
    @TempDir
    lateinit var home: Path

    private val calls: Path get() = home.resolve("calls")
    private val ledger: Path get() = home.resolve("state").resolve(SESSION_WAKES_FILE)

    /** seatd as its CLI answers `resolve` and `inbox send`. A `seatd-pipe` beside it makes it an install to use. */
    private fun standInSeatd(): Path {
        val bin = Files.createDirectories(home.resolve("bin"))
        val script = """
            #!/bin/sh
            echo "${'$'}*" >> "$calls"
            case "${'$'}2" in
              resolve) echo '{"ok":true,"command":"resolve","result":{"seat":"made-up-seat"}}' ;;
              inbox) echo '{"ok":true,"command":"inbox","result":{}}' ;;
              *) exit 2 ;;
            esac
        """.trimIndent() + "\n"
        listOf("seatd" to script, "seatd-pipe" to "#!/bin/sh\nexit 0\n").forEach { (name, text) ->
            check(Files.writeString(bin.resolve(name), text).toFile().setExecutable(true))
        }
        return bin
    }

    /** A live session, this very process, whose conversation was cut by a limit after a tool's result. A second start
     *  finds the same one. */
    private fun stoppedSession(): Path {
        val now = System.currentTimeMillis()
        val registry = Files.createDirectories(home.resolve(".claude/sessions"))
        if (Files.exists(home.resolve(".claude/projects/made-up/$SESSION.jsonl"))) return registry
        val pid = ProcessHandle.current().pid()
        Files.writeString(
            registry.resolve("$pid.json"),
            """{"pid":$pid,"sessionId":"$SESSION","startedAt":$now,"updatedAt":$now,"status":"idle"}""",
        )
        fun line(secondsAgo: Long, type: String, message: String, more: String = "") =
            """{"type":"$type","isSidechain":false,$more"message":$message,""" +
                """"timestamp":"${Instant.ofEpochMilli(now - secondsAgo * 1_000)}"}"""
        val call = """{"type":"tool_use","id":"t1","name":"Bash","input":{}}"""
        val result = """{"type":"tool_result","tool_use_id":"t1","content":"built"}"""
        val limit = """{"type":"text","text":"You've hit your usage limit. Try again in 5 minutes."}"""
        val project = Files.createDirectories(home.resolve(".claude/projects/made-up"))
        Files.write(
            project.resolve("$SESSION.jsonl"),
            listOf(
                line(630, "user", """{"role":"user","content":"Build it"}"""),
                line(620, "assistant", """{"id":"m1","model":"made-up","content":[$call]}"""),
                line(610, "user", """{"role":"user","content":[$result]}"""),
                line(
                    600,
                    "assistant",
                    """{"id":"m2","model":"<synthetic>","content":[$limit]}""",
                    more = """"error":"rate_limit","isApiErrorMessage":true,""",
                ),
            ),
        )
        return registry
    }

    /** Starts the daemon's own wake with [setting], waits until its ledger has [lines] lines, and lets it run for
     *  [lookMs] more, for a test that nothing further comes. */
    private fun ledgerAfter(setting: String, lines: Int, lookMs: Long = 0): List<String> = UserHome.within(home) {
        val vars = mapOf("HOME" to home.toString(), "PATH" to standInSeatd().toString())
        val paths = StatePaths(Files.createDirectories(home.resolve("state")), EnvReader { vars[it] }, home)
        val config = ConfigService(paths, envReader = EnvReader { vars[it] }, log = LogSink {})
        config.patch(mapOf("sessionWake" to setting))
        val sessions = SessionRegistry(stoppedSession(), RouteOfPid { SessionRoute.Direct })
        val wake = requireNotNull(SessionsWiring(sessions, emptyMap(), config, FixturePorts(), LogSink {}).sessionWake)
        wake.start()
        try {
            runBlocking {
                withTimeout(ARRIVAL_MS) {
                    while (Files.notExists(ledger) || Files.readAllLines(ledger).size < lines) delay(LOOK_MS)
                }
                delay(lookMs)
            }
        } finally {
            wake.stop()
        }
        Files.readAllLines(ledger)
    }

    @Test
    fun `a session on disk whose stated reset has passed is written down and sent its message through seatd`() {
        val written = ledgerAfter(KnobWords.WAKE_ON, lines = 2)
        val actions = written.map { it.substringAfter("\"action\":\"").substringBefore('"') }
        assertEquals(listOf("sending", "woken"), actions)
        assertTrue(written.all { "\"mid_work\":true" in it }, written.toString())
        val (resolve, send) = Files.readAllLines(calls)
        assertEquals("--json resolve --session $SESSION", resolve)
        assertTrue(send.startsWith("--json inbox send made-up-seat --id splice-wake-$SESSION-"), send)
        assertTrue(send.endsWith("[splice] Your plan's stated reset has passed. Continue where you left off."), send)
    }

    @Test
    fun `a stop already handled is not woken again however many other sessions were woken since`() {
        val handled = ledgerAfter(KnobWords.WAKE_ON, lines = 2)
        val others = (1..OTHER_SESSIONS).map { handled.last().replace(SESSION, "%08d-other".format(it)) }
        Files.write(ledger, others, StandardOpenOption.APPEND)

        val after = ledgerAfter(KnobWords.WAKE_ON, lines = 2, lookMs = QUIET_MS)

        assertEquals(handled, after.filter { SESSION in it }, "the restarted daemon adds nothing for it")
        assertEquals(2, Files.readAllLines(calls).size, "and seatd is asked nothing more")
    }

    @Test
    fun `as installed it writes the same session down and sends nothing`() {
        val written = ledgerAfter(KnobWords.WAKE_LIST, lines = 1)
        assertTrue("\"action\":\"would-wake\"" in written.single(), written.toString())
        assertTrue(Files.notExists(calls))
    }
}
