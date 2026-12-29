// NEW: session liveness is positive process evidence, not recent activity or registration presence.
package splice.app.provider.codex

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import splice.sessions.registry.ServedLaunchRows
import splice.sessions.registry.SessionAvailability
import splice.sessions.registry.SessionClient
import splice.sessions.registry.SessionListing
import splice.sessions.registry.SessionProcess
import splice.sessions.registry.SessionRecord
import splice.sessions.registry.SessionRoute
import splice.sessions.registry.SessionSource
import splice.sessions.registry.SessionStatus
import splice.upstream.Ticker
import java.io.IOException

@OptIn(ExperimentalCoroutinesApi::class)
class CodeModeSessionLivenessTest {
    @Test
    fun `stale processes remain live and only a positively gone process is dead`() = runTest {
        val source = ListingSource(
            SessionListing(
                listOf(
                    record("live", SessionAvailability.LIVE),
                    record("stale", SessionAvailability.STALE),
                    record("gone", SessionAvailability.GONE),
                    record("resumed", SessionAvailability.GONE),
                    record("resumed", SessionAvailability.LIVE),
                    record("at its prompt", SessionAvailability.LIVE).copy(status = SessionStatus("idle")),
                    record("one of two", SessionAvailability.LIVE).copy(status = SessionStatus("idle")),
                    record("one of two", SessionAvailability.STALE).copy(status = SessionStatus("busy")),
                ),
            ),
        )
        val probe = CodeModeSessionLiveness(
            backgroundScope,
            source,
            Ticker { false },
            StandardTestDispatcher(testScheduler),
        )
        runCurrent()
        assertTrue(probe("live") == true)
        assertTrue(probe("stale") == true)
        assertFalse(checkNotNull(probe("gone")))
        assertTrue(probe("resumed") == true)
        assertTrue(probe.idle("at its prompt"))
        assertFalse(probe.idle("one of two"), "its other client was last heard busy")
        assertNull(probe("headless"))
    }

    /** The registry's start trim reads this port in its own init, right after the daemon builds the probe,
     *  and spares an over-bound conversation only on `true` (CodeModeRecordRetention in CodexCodeModeSweeper).
     *  A first sample launched onto the scope had not landed by then, so a live conversation read as unknown
     *  and was trimmed. Nothing here runs the launched loop before the read, exactly as at daemon start. */
    @Test
    fun `the first sample has landed when the probe is built, before any start trim reads it`() = runTest {
        val source = ListingSource(SessionListing(listOf(record("live", SessionAvailability.LIVE))))
        val probe = CodeModeSessionLiveness(
            backgroundScope,
            source,
            Ticker { false },
            StandardTestDispatcher(testScheduler),
        )
        assertEquals(true, probe("live"), "the start trim read the live conversation as unknown")
    }

    @Test
    fun `an unavailable registry clears stale death evidence instead of declaring missing sessions dead`() = runTest {
        val next = CompletableDeferred<Unit>()
        var ticks = 0
        val source = ListingSource(SessionListing(listOf(record("session", SessionAvailability.GONE))))
        val probe = CodeModeSessionLiveness(
            backgroundScope,
            source,
            Ticker {
                if (ticks++ == 0) {
                    next.await()
                    true
                } else {
                    false
                }
            },
            StandardTestDispatcher(testScheduler),
        )
        runCurrent()
        assertEquals(false, probe("session"))
        source.listing = SessionListing(emptyList(), "fixture unavailable")
        next.complete(Unit)
        runCurrent()
        assertNull(probe("session"))
    }

    @Test
    fun `a failed refresh is logged and the next refresh still discovers the live process`() = runTest {
        var reads = 0
        val logs = mutableListOf<String>()
        val source = object : SessionSource {
            override fun read(): List<SessionRecord> = list().sessions
            override fun list(): SessionListing {
                if (reads++ == 0) throw IOException("fixture read failed")
                return SessionListing(listOf(record("session", SessionAvailability.LIVE)))
            }
        }
        var ticks = 0
        val probe = CodeModeSessionLiveness(
            backgroundScope,
            source,
            Ticker { ticks++ == 0 },
            StandardTestDispatcher(testScheduler),
            log = { logs += it },
        )
        runCurrent()
        assertEquals(true, probe("session"))
        assertEquals(1, logs.size)
    }

    @Test
    fun `a registration without a valid process id provides no death evidence`() = runTest {
        val source = ListingSource(
            SessionListing(
                listOf(
                    record("missing", SessionAvailability.GONE).withPid(null),
                    record("zero", SessionAvailability.GONE).withPid(0),
                    record("negative", SessionAvailability.GONE).withPid(-1),
                ),
            ),
        )
        val probe = CodeModeSessionLiveness(
            backgroundScope,
            source,
            Ticker { false },
            StandardTestDispatcher(testScheduler),
        )
        runCurrent()
        assertNull(probe("missing"))
        assertNull(probe("zero"))
        assertNull(probe("negative"))
    }

    @Test
    fun `registration removal is unknown until every witnessed client exits`() = runTest {
        val first = ProcessBuilder("cat").start()
        val second = ProcessBuilder("cat").start()
        try {
            val source = ListingSource(
                SessionListing(
                    listOf(
                        record("s", SessionAvailability.LIVE).withPid(first.pid()),
                        record("s", SessionAvailability.STALE).withPid(second.pid()),
                    ),
                ),
            )
            val ticks = Channel<Unit>(Channel.UNLIMITED)
            val probe = CodeModeSessionLiveness(
                backgroundScope,
                source,
                Ticker { ticks.receive(); true },
                StandardTestDispatcher(testScheduler),
            )
            val owner = checkNotNull(probe.owner("s"))
            source.listing = SessionListing(emptyList())
            first.outputStream.close()
            first.waitFor()
            ticks.send(Unit)
            runCurrent()
            assertNull(probe("s"))
            assertNull(probe.owner("s"))
            assertFalse(owner.confirmed())
            second.outputStream.close()
            second.waitFor()
            ticks.send(Unit)
            runCurrent()
            assertTrue(owner.confirmed())
            assertNull(probe("s"), "the proof belongs to a previous handoff, not every use of the id")
            source.listing = SessionListing(listOf(record("s", SessionAvailability.LIVE)))
            ticks.send(Unit)
            runCurrent()
            assertFalse(owner.confirmed())
        } finally {
            first.destroyForcibly()
            second.destroyForcibly()
        }
    }

    @Test
    fun `a served headless client needs its own exit proof not a gone launch row`() = runTest {
        val ticks = Channel<Unit>(Channel.UNLIMITED)
        val current = ProcessHandle.current().pid()
        var state = SessionAvailability.LIVE
        val probe = CodeModeSessionLiveness(
            backgroundScope,
            ListingSource(SessionListing(emptyList())),
            Ticker { ticks.receive(); true },
            StandardTestDispatcher(testScheduler),
            served = object : ServedLaunchRows {
                override fun rows() = listOf(record("headless", state).withPid(current))
            },
        )
        // The very first sample drives startup trimming, before the ticker can fire.
        val owner = checkNotNull(probe.owner("headless"))
        assertEquals(true, probe("headless"))
        state = SessionAvailability.GONE
        ticks.send(Unit)
        runCurrent()
        assertNull(probe("headless"))
        assertFalse(owner.confirmed())
    }

    private fun record(id: String, availability: SessionAvailability): SessionRecord = SessionRecord(
        sessionId = id,
        name = null,
        status = SessionStatus(),
        route = SessionRoute.Unknown,
        availability = availability,
        process = SessionProcess(
            pid = 123,
            cwd = null,
            startedAt = null,
            updatedAt = null,
            messagingSocketPath = null,
        ),
        client = SessionClient(kind = null, version = null),
    )

    private fun SessionRecord.withPid(pid: Long?): SessionRecord = copy(process = process.copy(pid = pid))

    private class ListingSource(var listing: SessionListing) : SessionSource {
        override fun read(): List<SessionRecord> = listing.sessions
        override fun list(): SessionListing = listing
    }
}
