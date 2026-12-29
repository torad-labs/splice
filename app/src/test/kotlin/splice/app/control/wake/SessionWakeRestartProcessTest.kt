// The wake across daemon restarts, as it runs installed: the daemon is a child JVM on the app's main class, stopped and
// started again on the same state folder. Only seatd is a stand-in, a program on its PATH.
package splice.app.control.wake

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import splice.core.testing.TestPorts
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.StandardOpenOption
import java.util.concurrent.TimeUnit

// why: a cold JVM on a loaded worker starts the daemon and two stand-in processes well inside this.
private const val ARRIVAL_MS = 120_000L
private const val LOOK_MS = 50L

// More lines than the 2 MiB a start used to read back.
private const val OTHER_SESSIONS = 20_000

// Stops while the daemon is down, at its prompt: a daemon wakes sessions cut in the middle of work before it.
private const val LATER_SESSION = "99999999-2222-4333-8444-555555555555"

class SessionWakeRestartProcessTest {
    @TempDir
    lateinit var home: Path

    private val stopped by lazy { StoppedSessionHome(home) }
    private val state: Path get() = home.resolve("state")
    private val ledger: Path get() = state.resolve(SESSION_WAKES_FILE)
    private val output: Path get() = home.resolve("daemon.out")

    private fun start(): Process {
        val builder = ProcessBuilder(
            ProcessHandle.current().info().command().orElse("java"),
            "-Duser.home=$home",
            "-cp",
            System.getProperty("java.class.path"),
            "splice.app.MainKt",
            "daemon",
        ).directory(home.toFile()).redirectErrorStream(true)
            .redirectOutput(ProcessBuilder.Redirect.appendTo(output.toFile()))
        builder.environment().apply {
            keys.removeIf { it.startsWith("SPLICE_") || it.startsWith("CLAUDEX_") || it.startsWith("XDG_") }
            put("HOME", home.toString())
            put("PATH", "${stopped.standInSeatd()}:${System.getenv("PATH")}")
            put("SPLICE_CONFIG", home.resolve("splice.toml").toString())
            put("SPLICE_STATE_DIR", state.toString())
        }
        return builder.start()
    }

    /** Runs the daemon until [seen] holds, and stops it as a service manager does. */
    private fun daemonUntil(what: String, seen: () -> Boolean) {
        val daemon = start()
        try {
            val deadline = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(ARRIVAL_MS)
            while (!seen()) {
                val ended = daemon.waitFor(LOOK_MS, TimeUnit.MILLISECONDS)
                assertFalse(ended, "the daemon ended before $what: ${Files.readString(output)}")
                assertTrue(System.nanoTime() < deadline, "no sign that $what: ${Files.readString(output)}")
            }
        } finally {
            daemon.destroy()
            daemon.waitFor()
        }
    }

    private fun ledgerLines(): List<String> = if (Files.exists(ledger)) Files.readAllLines(ledger) else emptyList()

    @Test
    fun `a stop already handled is not woken again however many other sessions were woken since`() {
        stopped.register()
        Files.createDirectories(state)
        Files.writeString(state.resolve("config.json"), """{"sessionWake":"on"}""")
        Files.writeString(home.resolve("splice.toml"), "[daemon]\ncontrol_port = ${TestPorts.reserve()}\n")

        daemonUntil("the session was woken") { ledgerLines().size == 2 }
        val handled = ledgerLines()
        val others = (1..OTHER_SESSIONS).map { handled.last().replace(STOPPED_SESSION, "%08d-other".format(it)) }
        Files.write(ledger, others, StandardOpenOption.APPEND)
        val client = ProcessBuilder("cat").start()
        try {
            stopped.register(LATER_SESSION, client.pid(), midWork = false)
            daemonUntil("the later session was woken") { ledgerLines().count { LATER_SESSION in it } == 2 }
        } finally {
            client.destroy()
        }

        val added = ledgerLines().filter { STOPPED_SESSION in it }
        assertEquals(handled, added, "the restarted daemon adds nothing for it")
        val sends = Files.readAllLines(stopped.calls).filter { "inbox send" in it && STOPPED_SESSION in it }
        assertEquals(1, sends.size, "and seatd is given no second message for it: $sends")
    }
}
