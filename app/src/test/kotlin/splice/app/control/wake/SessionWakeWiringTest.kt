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

// why: a cold JVM on a loaded worker starts two stand-in processes well inside this.
private const val ARRIVAL_MS = 60_000L
private const val LOOK_MS = 50L

class SessionWakeWiringTest {
    @TempDir
    lateinit var home: Path

    private val stopped by lazy { StoppedSessionHome(home) }
    private val calls: Path get() = stopped.calls
    private val ledger: Path get() = home.resolve("state").resolve(SESSION_WAKES_FILE)

    /** Starts the daemon's own wake with [setting], null for a config no one has touched, and waits until its ledger
     *  has [lines] lines. */
    private fun ledgerAfter(setting: String?, lines: Int): List<String> = UserHome.within(home) {
        val vars = mapOf("HOME" to home.toString(), "PATH" to stopped.standInSeatd().toString())
        val paths = StatePaths(Files.createDirectories(home.resolve("state")), EnvReader { vars[it] }, home)
        val config = ConfigService(paths, envReader = EnvReader { vars[it] }, log = LogSink {})
        setting?.let { config.patch(mapOf("sessionWake" to it)) }
        val sessions = SessionRegistry(stopped.register(), RouteOfPid { SessionRoute.Direct })
        val wake = requireNotNull(SessionsWiring(sessions, emptyMap(), config, FixturePorts(), LogSink {}).sessionWake)
        wake.start()
        try {
            runBlocking {
                withTimeout(ARRIVAL_MS) {
                    while (Files.notExists(ledger) || Files.readAllLines(ledger).size < lines) delay(LOOK_MS)
                }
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
        assertEquals("--json resolve --session $STOPPED_SESSION", resolve)
        assertTrue(send.startsWith("--json inbox send made-up-seat --id splice-wake-$STOPPED_SESSION-"), send)
        assertTrue(send.endsWith("[splice] Your plan's stated reset has passed. Continue where you left off."), send)
    }

    @Test
    fun `as installed it writes the same session down and sends nothing`() {
        val written = ledgerAfter(setting = null, lines = 1)
        assertTrue("\"action\":\"would-wake\"" in written.single(), written.toString())
        assertTrue(Files.notExists(calls))
    }
}
