package splice.codemode.bridge

import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import splice.codemode.bridge.state.CodeModeKeyLocks
import splice.codemode.bridge.state.CodeModeRegistryAccess
import splice.codemode.bridge.state.CodeModeSourceEnds
import splice.codemode.bridge.state.CodeModeStateJournal
import splice.codemode.bridge.state.CodeModeTurnIdentity
import splice.codemode.bridge.state.lease.CodeModeCellLease
import splice.codemode.bridge.state.lease.CodeModeSessionAlive
import splice.codemode.bridge.state.save.CodeModeStateWrite
import splice.codemode.bridge.stream.CodeModeLiveRound
import splice.codemode.bridge.stream.CodeModeSourceLease
import splice.codemode.bridge.stream.CodeModeStreamAdmission
import splice.upstream.sse.CustomToolSource
import java.io.IOException
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicReference
import java.util.concurrent.locks.ReentrantLock
import kotlin.time.Duration.Companion.hours

class CodeModeLockOrderTest : CodeModeBridgeTestSupport() {

    @Test
    fun `retry ownership waits for pending ids under the key without sweeping a dead session`() {
        val state = LiveState()
        state.dead.set(true)
        val failure = AtomicReference<Throwable?>()
        val owns = AtomicBoolean(false)
        val lookup = daemon(failure) {
            owns.set(state.round.owns(turn("client-pending")))
        }
        state.registry.changes.edit(state.record) {
            lookup.start()
            waiting(lookup)
            state.record.update {
                val pendingCall = CodeModePending(
                    "runtime-pending",
                    "client-pending",
                    "Read",
                    JsonObject(emptyMap()),
                    true,
                )
                copy(progress = progress.copy(pending = progress.pending + pendingCall))
            }
        }
        lookup.join(WAIT_MILLIS)
        assertFalse(lookup.isAlive, "ownership must finish after the pending change releases its key")
        assertNull(failure.get())
        assertTrue(owns.get(), "ownership must see the pending id published before its key was released")
        assertEquals(
            CodeModePhase.ACTIVE,
            state.record.phase,
            "a retry ownership read must never reap the dead session",
        )
        assertTrue(state.record.live.sourceEnd != null, "the read must not end a source lease")
    }

    @Test
    fun `a late reader failure cannot recreate an expired record`() {
        val state = LiveState()
        state.registry.changes.edit(state.record) {
            it.update {
                val stale = progress.updatedAt - 25.hours.inWholeMilliseconds
                copy(progress = progress.copy(updatedAt = stale))
            }
        }
        state.registry.recordsFor(state.record.key)
        assertTrue(stateFiles.records().isEmpty(), "expiry must remove the retained record")
        state.registry.lose(state.record, "late source reader failure")
        assertTrue(
            stateFiles.records().isEmpty(),
            "a reader reaching its key after expiry must not recreate its record",
        )
    }

    @Test
    fun `abandoning an expired owner cannot journal its interruption completion back into the store`() {
        val state = LiveState()
        state.registry.lose(state.record, "the previous head ended")
        val abandoned = state.registry.recordsFor(state.record.key).single()
        state.registry.changes.edit(abandoned) {
            it.update {
                val stale = progress.updatedAt - 25.hours.inWholeMilliseconds
                copy(progress = progress.copy(updatedAt = stale))
            }
        }
        state.registry.recordsFor(abandoned.key)
        assertTrue(stateFiles.records().isEmpty(), "the owner's key was expired before abandon completed")
        state.registry.lose(abandoned, "additional client content arrived")
        state.machine.interrupt(abandoned)
        assertTrue(stateFiles.records().isEmpty(), "abandon completion must not resurrect an expired owner")
    }

    @Test
    fun `a live changed record retries a failed purge without restoring the expired record beside it`() {
        val fail = AtomicBoolean()
        val state = LiveState(
            writer = CodeModeStateWrite { path, text ->
                if (fail.getAndSet(false)) throw IOException("synthetic failed purge")
                CodeModeStateJournal.write(path, text)
            },
        )
        val now = state.record.progress.updatedAt
        state.registry.changes.edit(state.record) {
            it.update {
                val stale = progress.updatedAt - 25.hours.inWholeMilliseconds
                copy(progress = progress.copy(updatedAt = stale))
            }
        }
        fail.set(true)
        assertThrows(CodeModePersistenceException::class.java) { state.registry.recordsFor(state.record.key) }
        val next = CodeModeRecords.of(state.record.key, 1, now)
        assertTrue(state.registry.add(next))
        assertEquals(
            setOf(next.id),
            stateFiles.records().map { it.getValue("id").jsonPrimitive.content }.toSet(),
            "a cell delta must not skip the conversation purge still pending on disk",
        )
    }

    @Test
    fun `expiry releases every registry lock before ending its leased reader`() {
        val state = LiveState()
        endedAfterKey(state, "expiry") {
            state.registry.changes.edit(state.record) {
                it.update {
                    val stale = progress.updatedAt - 25.hours.inWholeMilliseconds
                    copy(progress = progress.copy(updatedAt = stale))
                }
            }
            state.registry.recordsFor(state.record.key)
        }
    }

    @Test
    fun `admission eviction releases every registry lock before ending its leased reader`() {
        val state = LiveState(CodeModeRetention(records = 1))
        endedAfterKey(state, "eviction") {
            state.record.update { copy(phase = CodeModePhase.COMPLETED) }
            assertTrue(state.registry.add(CodeModeRecords.of(state.record.key, 1)))
        }
    }

    @Test
    fun `deferred endings stay on their thread through nested and failing lock scopes`() {
        val state = LiveState()
        val first = CodeModeRegistryAccess(ReentrantLock(), CodeModeKeyLocks())
        val second = CodeModeRegistryAccess(ReentrantLock(), CodeModeKeyLocks())
        val rounds = ConcurrentHashMap<String, CodeModeLiveRound>()
        rounds["first"] = state.round
        rounds["second"] = state.round
        val deferred = CountDownLatch(1)
        val release = CountDownLatch(1)
        val failure = AtomicReference<Throwable?>()
        val expected = IllegalStateException("synthetic scope failure")
        val holder = daemon(failure) {
            first.withKey("first") {
                first.tryKey("first") {
                    CodeModeSourceEnds.defer(CodeModeSourceLease("first", state.round, rounds))
                }
                assertTrue(rounds.containsKey("first"), "a nested key scope must not end an outer scope's lease")
                deferred.countDown()
                check(release.await(WAIT_MILLIS, TimeUnit.MILLISECONDS))
                throw expected
            }
        }
        holder.start()
        try {
            assertTrue(deferred.await(WAIT_MILLIS, TimeUnit.MILLISECONDS))
            second.tryKey("second") {
                CodeModeSourceEnds.defer(CodeModeSourceLease("second", state.round, rounds))
                assertTrue(rounds.containsKey("second"), "tryKey must defer its lease until the monitor releases")
            }
            assertFalse(rounds.containsKey("second"))
            assertTrue(rounds.containsKey("first"), "a different thread must not drain the first thread's lease")
        } finally {
            release.countDown()
            holder.join(WAIT_MILLIS)
        }
        assertFalse(holder.isAlive)
        assertTrue(failure.get() === expected, "the original failing scope must survive lease cleanup")
        assertFalse(rounds.containsKey("first"), "a failing outer scope must still end its own deferred lease")
    }

    /** Ownership still takes lifecycle then key; the consumer read afterwards checks the revoked source fence. */
    private fun readSource(state: LiveState) = runBlocking {
        state.round.switching.customToolSource(CustomToolSource.Delta(state.record.origin.outerCallId, ";next"))
        state.round.owns(turn("source-consumer"))
        state.round.source.view().read()
    }

    private fun endedAfterKey(state: LiveState, site: String, ending: Runnable) {
        val readerError = AtomicReference<Throwable?>()
        val endingError = AtomicReference<Throwable?>()
        val reader = daemon(readerError) {
            readSource(state)
        }
        val end = daemon(endingError) {
            state.registry.changes.edit(state.record) {
                reader.start()
                waiting(reader)
                ending.run()
            }
        }
        end.start()
        end.join(WAIT_MILLIS)
        assertFalse(end.isAlive, "$site must release the outer key and monitor before stopping the reader")
        reader.join(WAIT_MILLIS)
        assertFalse(reader.isAlive, "the revoked reader must leave its key wait")
        assertNull(endingError.get())
        assertNull(readerError.get(), "disposed capture must discard the delta without tearing the response")
        assertEquals("", state.record.origin.source)
        assertNull(state.record.live.sourceEnd)
    }

    private inner class LiveState(
        retention: CodeModeRetention = CodeModeRetention(),
        writer: CodeModeStateWrite? = null,
        beforeEnd: Runnable? = null,
    ) {
        val dead = AtomicBoolean(false)
        var onDeath = Runnable {}
        private val config = CodeModeBridgeConfig(
            { error("no runtime is needed") },
            stateLocation(),
            retention = retention,
            cellLease = CodeModeCellLease(
                sessionAlive = CodeModeSessionAlive {
                    if (dead.get()) {
                        onDeath.run()
                        false
                    } else {
                        true
                    }
                },
            ),
        )
        val registry = CodexCodeModeRegistry(config, Json, 1.hours, writer)
        val machine = CodexCodeModeMachine(config, registry, CodexCodeModeValidation(config))
        val record = CodeModeRecords.of(CodeModeTurnIdentity().turnKey(turn()), 0, config.clock.millis()).also {
            it.update { copy(sessionId = turn().sessionId, origin = origin.copy(source = "")) }
        }
        val round = CodeModeLiveRound(
            config,
            registry,
            CodexCodeModeWire(Json, {}),
            CodeModeStreamAdmission { record },
            RecordingSink(),
        )

        init {
            assertTrue(registry.add(record))
            record.update { copy(phase = CodeModePhase.ACTIVE) }
            runBlocking {
                round.switching.customToolSource(
                    CustomToolSource.Started(outer(record.origin.outerCallId, source = "")),
                )
            }
            val rounds = ConcurrentHashMap<String, CodeModeLiveRound>()
            rounds[record.id] = round
            record.live.sourceEnd = CodeModeSourceLease(record.id, round, rounds, beforeEnd)
        }
    }

    private fun daemon(failure: AtomicReference<Throwable?>, action: Runnable): Thread = Thread(action).apply {
        isDaemon = true
        uncaughtExceptionHandler = Thread.UncaughtExceptionHandler { _, error -> failure.set(error) }
    }

    private fun waiting(thread: Thread) {
        val deadline = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(WAIT_MILLIS)
        while (thread.isAlive && thread.state != Thread.State.WAITING) {
            if (System.nanoTime() >= deadline) break
            Thread.onSpinWait()
        }
        assertEquals(Thread.State.WAITING, thread.state, "the source operation must wait for the held record key")
    }
}

// why: each lock interleaving fails by name instead of leaving a blocked test process unbounded.
private const val WAIT_MILLIS = 5_000L
