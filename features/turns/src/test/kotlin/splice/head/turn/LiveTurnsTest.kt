// NEW: V4-319 — one head's live turns and the operator's stop, on real gate slots and a stepped clock.
//
// What is pinned: a turn is listed from admission until its slot is released and no longer; a stop
// cancels exactly the turn's own job with an OperatorStop, including a stop that lands before the
// drive has a job; and the stop's mark refuses the session's stream=false re-send of the same
// messages ONCE, inside the window, and nothing else. HeadServerTurnStopTest proves the same on the
// wire through a real head.
package splice.head.turn

import kotlinx.coroutines.Job
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.jsonObject
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNotEquals
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import splice.core.perf.PerfKeys
import splice.core.perf.TurnPerf
import splice.core.turn.ReasoningDisplay
import splice.core.turn.TurnMeta
import splice.core.turn.TurnReasoning
import splice.core.turn.TurnRoute
import splice.core.turn.TurnScope
import splice.core.util.ElapsedClock
import splice.head.admission.admittedSlot
import splice.head.wire.TurnIdMint
import splice.upstream.retry.InflightGate
import java.util.concurrent.FutureTask
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger

class LiveTurnsTest {

    private var now = 1_000L
    private var minted = 0
    private val turns = LiveTurns(clock = ElapsedClock { now }, ids = TurnIdMint { "turn-${++minted}" })
    private val gate = InflightGate({ 4 })

    private fun slot(): InflightGate.Slot = runBlocking { gate.admittedSlot() }

    private fun meta(session: String?, model: String = "gpt-5.6-sol", compact: Boolean = false) = TurnMeta(
        compact = compact,
        reasoning = TurnReasoning(
            showReasoning = ReasoningDisplay.TEXT,
            effort = "high",
            summary = "detailed",
            budgetTokens = null,
        ),
        route = TurnRoute(
            stream = true,
            originalModel = "claude-codex--$model",
            upstreamModel = model,
            clientMaxTokens = 8000,
        ),
        scope = TurnScope(sessionId = session),
    )

    private fun request(text: String, stream: Boolean): JsonObject = Json.parseToJsonElement(
        """{"model":"claude-codex--gpt-5.6-sol","stream":$stream,
            "messages":[{"role":"user","content":"$text"}]}""",
    ).jsonObject

    private fun hash(text: String): String? = MessagesHash.of(request(text, stream = true))

    /** A turn admitted with its own fresh telemetry, for the tests that pin listing, stopping and the
     *  re-send mark and do not care what the row's counters say. The tests that DO care call
     *  [LiveTurns.admitted] directly with a perf they keep, because the counters are written on it. */
    private fun LiveTurns.admit(slot: InflightGate.Slot, meta: TurnMeta, messagesHash: String?) =
        admitted(slot, meta, messagesHash, TurnPerf(clock = ElapsedClock { now }))

    /** What [job] completed with, read through the public completion handler: a cancelled plain Job
     *  completes at once, and a handler on a completed job runs immediately. Null while it runs. */
    private fun causeOf(job: Job): Throwable? {
        var cause: Throwable? = null
        job.invokeOnCompletion { cause = it }
        return cause
    }

    @Test
    fun `a turn is listed from admission until its slot is released, oldest first, with its age`() {
        val first = slot()
        turns.admit(first, meta("sess-a", compact = true), hash("go"))
        now += 50
        val second = slot()
        turns.admit(second, meta(null, model = "gpt-5.6-terra"), null)
        now += 25

        assertEquals(
            listOf(
                LiveTurn("turn-1", "sess-a", "gpt-5.6-sol", stopped = false, silence = TurnSilence(75)),
                LiveTurn("turn-2", null, "gpt-5.6-terra", stopped = false, silence = TurnSilence(25)),
            ),
            turns.list(),
        )

        first.release()
        assertEquals(listOf("turn-2"), turns.list().map { it.id })
        second.release()
        assertEquals(emptyList<LiveTurn>(), turns.list())
    }

    @Test
    fun `reading the list never fails as the one live turn ends`() {
        val reading = AtomicBoolean(true)
        val sawTheTurn = AtomicInteger()
        val ending = FutureTask<Unit> {
            var ended = 0
            // Turns go on ending until enough reads have landed inside one, however late the reader starts.
            while (reading.get()) {
                if (ended >= ENDING_TURNS && sawTheTurn.get() >= READS_INSIDE_A_TURN) break
                val only = slot()
                turns.admit(only, meta(null), null)
                only.release()
                ended++
            }
        }
        Thread(ending).start()
        var failure: Throwable? = null
        while (!ending.isDone && failure == null) {
            failure = runCatching {
                turns.sayings()
                if (turns.list().isNotEmpty()) sawTheTurn.incrementAndGet()
            }.exceptionOrNull()
        }
        reading.set(false)
        ending.get() // a turn that failed to start or end fails the test here

        assertNull(failure, "the console reads the turns while one of them ends: $failure")
        assertTrue(sawTheTurn.get() >= READS_INSIDE_A_TURN, "the reads and the endings overlapped: $sawTheTurn")
    }

    @Test
    fun `a stop cancels the turn's own job with an OperatorStop`() {
        val slot = slot()
        turns.admit(slot, meta("sess-a"), hash("go"))
        val job = Job()
        turns.driving(slot, job)
        val otherSlot = slot()
        turns.admit(otherSlot, meta("sess-b"), hash("go"))
        val other = Job()
        turns.driving(otherSlot, other)

        assertTrue(turns.stop("turn-1"))

        assertTrue(job.isCancelled, "the stopped turn's job is cancelled")
        assertTrue(causeOf(job) is OperatorStop, "${causeOf(job)}")
        assertTrue(other.isActive, "no other turn's job is touched")
        assertEquals(
            mapOf("turn-1" to true, "turn-2" to false),
            turns.list().associate { it.id to it.stopped },
            "listed as stopped until the slot goes, and the other turn runs on",
        )
        slot.release()
        otherSlot.release()
        assertFalse(turns.stop("turn-1"), "a released turn is no longer live")
    }

    @Test
    fun `a stop that lands before the drive has a job cancels the job when it arrives`() {
        val slot = slot()
        turns.admit(slot, meta("sess-a"), hash("go"))
        turns.stop("turn-1")
        val job = Job()

        turns.driving(slot, job)

        assertTrue(causeOf(job) is OperatorStop, "${causeOf(job)}")
    }

    @Test
    fun `a job for a slot that was never admitted is left alone`() {
        val job = Job()
        turns.driving(slot(), job)
        assertFalse(job.isCancelled)
        assertFalse(turns.stop("turn-1"), "an id nothing minted is not live")
    }

    @Test
    fun `a held source and its continuation share one live row and stop both jobs`() {
        val original = slot()
        turns.admit(original, meta("source-session"), hash("go"))
        val first = Job()
        val raw = Job()
        turns.driving(original, first)
        turns.driving(original, raw)
        val lease = original.retainSource("source-session")
        first.complete()
        original.release()
        val resumed = checkNotNull(gate.resumeSource("source-session"))
        val current = Job()
        turns.admit(resumed, meta("source-session"), hash("result"))
        turns.driving(resumed, current)

        assertEquals(listOf("turn-1"), turns.list().map { it.id }, "one counted source is one listed turn")
        assertEquals("turn-1", gate.snapshot().live.single().turnId, "a borrowed handle keeps its source stop id")
        turns.stop("turn-1")
        assertTrue(causeOf(raw) is OperatorStop)
        assertTrue(causeOf(current) is OperatorStop)
        assertTrue(turns.refusesResend("source-session", request("result", stream = false)))
        resumed.release()
        assertEquals(1, turns.list().size, "the raw owner still holds the live row")
        lease.release()
        assertTrue(turns.list().isEmpty())
    }

    @Test
    fun `the stop's mark refuses that session's re-send of the same messages once, inside the window`() {
        val slot = slot()
        turns.admit(slot, meta("sess-a"), hash("go"))
        turns.stop("turn-1")
        now += STOP_RESEND_WINDOW_MS

        assertFalse(turns.refusesResend("sess-b", request("go", stream = false)), "another session")
        assertFalse(turns.refusesResend(null, request("go", stream = false)), "no session")
        assertFalse(turns.refusesResend("sess-a", request("other", stream = false)), "other messages")
        assertTrue(turns.refusesResend("sess-a", request("go", stream = false)), "the re-send, at the window's edge")
        assertFalse(turns.refusesResend("sess-a", request("go", stream = false)), "the mark is used once")
    }

    @Test
    fun `a re-send after the window goes through, and the stale mark is spent`() {
        turns.admit(slot(), meta("sess-a"), hash("go"))
        turns.stop("turn-1")
        now += STOP_RESEND_WINDOW_MS + 1

        assertFalse(turns.refusesResend("sess-a", request("go", stream = false)))
    }

    @Test
    fun `a second stop of the same turn answers again and leaves no second mark`() {
        turns.admit(slot(), meta("sess-a"), hash("go"))
        turns.stop("turn-1")
        assertTrue(turns.refusesResend("sess-a", request("go", stream = false)))

        assertTrue(turns.stop("turn-1"))

        assertFalse(turns.refusesResend("sess-a", request("go", stream = false)))
    }

    @Test
    fun `a turn with no session is stopped and marks nothing`() {
        val slot = slot()
        turns.admit(slot, meta(null), null)
        val job = Job()
        turns.driving(slot, job)

        assertTrue(turns.stop("turn-1"))

        assertTrue(job.isCancelled)
        assertFalse(turns.refusesResend(null, request("go", stream = false)))
    }

    @Test
    fun `a new stop prunes marks already past the window`() {
        turns.admit(slot(), meta("sess-a"), hash("go"))
        turns.stop("turn-1")
        now += STOP_RESEND_WINDOW_MS + 1
        turns.admit(slot(), meta("sess-b"), hash("go"))
        turns.stop("turn-2")
        now -= STOP_RESEND_WINDOW_MS + 1

        assertFalse(turns.refusesResend("sess-a", request("go", stream = false)), "pruned by the later stop")
        assertTrue(turns.refusesResend("sess-b", request("go", stream = false)))
    }

    @Test
    fun `a Gemini system fallback consumes one Stop mark and preserves text and metadata`() {
        fun body(content: String, extra: String = "", config: Boolean = false): JsonObject {
            val field = if (config) ""","output_config":{"effort":"high"}""" else ""
            return Json.parseToJsonElement(
                """{"model":"claude-antigravity--gem-4-neon","stream":false,
                    "messages":[{"role":"user","content":"go"},
                      {"role":"system","content":"$content","name":"policy$extra"$field}]}""",
            ).jsonObject
        }
        for ((index, text) in listOf("", "Use the staging project").withIndex()) {
            val session = "retry-$index"
            turns.admit(slot(), meta(session), MessagesHash.of(body(text, config = true)))
            turns.stop("turn-${index + 1}")
            assertFalse(turns.refusesResend(session, body("$text changed")))
            assertFalse(turns.refusesResend(session, body(text, extra = "-new")))
            assertTrue(turns.refusesResend(session, body(text)))
            assertFalse(turns.refusesResend(session, body(text)))
        }
    }

    @Test
    fun `the stop mark ignores stream and only the trailing Gemini environment control`() {
        assertEquals(MessagesHash.of(request("go", stream = true)), MessagesHash.of(request("go", stream = false)))
        assertNotEquals(MessagesHash.of(request("go", stream = true)), MessagesHash.of(request("stop", stream = true)))
        assertNull(MessagesHash.of(Json.parseToJsonElement("""{"stream":false}""").jsonObject))

        val withPerTurnControl = Json.parseToJsonElement(
            """{"model":"claude-antigravity--gem-4-neon","stream":true,
                "messages":[
                  {"role":"user","content":"go"},
                  {"role":"system","content":"# Environment","output_config":{"effort":"high"}}
                ]}""",
        ).jsonObject
        val withoutPerTurnControl = Json.parseToJsonElement(
            """{"model":"claude-antigravity--gem-4-neon","stream":false,
                "messages":[
                  {"role":"user","content":"go"},
                  {"role":"developer","content":"# Environment updated"}
                ]}""",
        ).jsonObject
        assertEquals(MessagesHash.of(request("go", stream = true)), MessagesHash.of(withPerTurnControl))
        assertEquals(MessagesHash.of(withPerTurnControl), MessagesHash.of(withoutPerTurnControl))

        turns.admit(slot(), meta("sess-retry"), MessagesHash.of(withPerTurnControl))
        turns.stop("turn-1")
        for (role in listOf("system", "developer")) {
            val changed = Json.parseToJsonElement(
                """{"model":"claude-antigravity--gem-4-neon","stream":false,
                    "messages":[{"role":"$role","content":"Summarize only"},{"role":"user","content":"go"}]}""",
            ).jsonObject
            assertFalse(turns.refusesResend("sess-retry", changed))
        }
        val stableTail = Json.parseToJsonElement(
            """{"model":"claude-antigravity--gem-4-neon","stream":false,
                "messages":[{"role":"user","content":"go"},{"role":"developer","content":"Do not edit"}]}""",
        ).jsonObject
        assertFalse(turns.refusesResend("sess-retry", stableTail))
        val revised = Json.parseToJsonElement(
            """{"model":"claude-antigravity--gem-4-neon","stream":false,
                "messages":[{"role":"user","content":"go"},
                  {"role":"system","content":"Current environment\nDo not edit"}]}""",
        ).jsonObject
        assertFalse(turns.refusesResend("sess-retry", revised))
        assertTrue(turns.refusesResend("sess-retry", withoutPerTurnControl))
    }

    /** V4-444: the console hears from a session while its turn is live, however long ago it started, so the registry names
     *  the session of every live turn on every head, and forgets it when the slot is released. */
    @Test
    fun `the registry names the session of every turn live on any head, and drops it on release`() {
        val grok = LiveTurns(clock = ElapsedClock { now }, ids = TurnIdMint { "grok-${++minted}" })
        val byHead = LiveTurnsByHead().apply {
            put("codex", turns)
            put("grok", grok)
        }
        val codexTurn = slot().also { turns.admit(it, meta("sess-a"), null) }
        val grokTurn = slot().also { grok.admit(it, meta("sess-b"), null) }
        val anonymous = slot().also { turns.admit(it, meta(null), null) }
        assertEquals(setOf("sess-a", "sess-b"), byHead.sessions(), "a turn with no session names none")
        codexTurn.release()
        assertEquals(setOf("sess-b"), byHead.sessions())
        grokTurn.release()
        anonymous.release()
        assertEquals(emptySet<String>(), byHead.sessions())
    }

    /** THE ARM THAT MAKES idleMs READABLE AT ALL. Two turns gone quiet for exactly the same time, one
     *  that has never heard from the provider and one that answered first. Their idleMs is identical to
     *  the millisecond, which is the whole problem: the watchdog holds the first against
     *  firstByteTimeout, where two minutes of silence is a model thinking, and the second against the
     *  stall tiers, where the same two minutes is a model that stopped. A console reading idle alone
     *  has to give both the same word, and either word is wrong for one of them. */
    @Test
    fun `two turns silent for the same time are told apart by whether the provider has answered`() {
        val waiting = slot()
        turns.admit(waiting, meta("sess-prefill"), hash("go"))
        val answering = slot()
        turns.admit(answering, meta("sess-streaming"), hash("go"))
        answering.received()
        now += 120_000

        val listed = turns.list().associateBy { it.session }

        assertEquals(120_000L, listed.getValue("sess-prefill").silence.idleMs)
        assertEquals(120_000L, listed.getValue("sess-streaming").silence.idleMs, "the same silence, to the ms")
        assertFalse(listed.getValue("sess-prefill").silence.seenOutput, "nothing came back: this one is a prefill")
        assertTrue(listed.getValue("sess-streaming").silence.seenOutput, "this one answered, and then went quiet")
    }

    /** A RESUME AND A RETRY ARE READ OFF THE COUNTERS THAT RECORD THEM, AND THEY ARE TWO NUMBERS.
     *  The re-anchor writes REANCHORS where it happens (DriveSignals.onReanchor) and the upstream's
     *  refusal writes RETRIES where it happens (UpstreamAttempt.markRetry); both land on the turn's
     *  own TurnPerf, which is why the row holds it. Driven here by writing those counters rather than
     *  by running a provider, because the arm is the ROW'S READ of them, not the dialects' writes.
     *
     *  WHAT THIS REPLACED, AND WHY. The first build counted a resume off
     *  `InflightGate.Slot.resumedSource` — a borrowed handle re-admitted over a held source's permit.
     *  That reads as a resume and is not one: `AdmittedTurn.settle` keeps a borrowed handle only when
     *  `roundInterceptor.resumesSource()` is true, which in production is only the codex code-mode
     *  bridge, when a LATER CLIENT REQUEST joins a stream splice still holds. The client sent that and
     *  knows about it; a re-anchor is splice re-POSTing after silence, invisibly. And a re-anchor never
     *  reaches admission at all. So the old arm passed while the field was 0 forever on every head but
     *  one, which is why this test now drives the counter and not the gate. */
    @Test
    fun `the row reports the turn's own re-anchors and upstream retries, and a new turn starts at zero`() {
        val held = slot()
        val perf = TurnPerf(clock = ElapsedClock { now })
        turns.admitted(held, meta("source-session"), hash("go"), perf)

        turns.list().single().silence.let {
            assertEquals(0, it.resumes, "a turn that has run straight through has been re-anchored none")
            assertEquals(0, it.retries, "and upstream has refused it none")
        }

        perf.add(PerfKeys.RETRIES, 1)
        turns.list().single().silence.let {
            assertEquals(1, it.retries, "upstream refused it once and splice re-POSTed")
            assertEquals(0, it.resumes, "which is not a re-anchor and must not read as one")
        }

        perf.add(PerfKeys.REANCHORS, 1)
        perf.add(PerfKeys.REANCHORS, 1)
        turns.list().single().silence.let {
            assertEquals(2, it.resumes, "two silences ended by splice re-POSTing from its own salvage")
            assertEquals(1, it.retries, "and the refusal count is untouched: different cause, different number")
        }

        held.release()
        val fresh = slot()
        turns.admitted(fresh, meta("other-session"), hash("go"), TurnPerf(clock = ElapsedClock { now }))
        turns.list().single().silence.let {
            assertEquals(0, it.resumes, "a different turn carries none of that history")
            assertEquals(0, it.retries)
        }
        fresh.release()
    }

    /** Why the fact is its own flag and not lastByte compared against admission: a fast provider's
     *  first byte lands in the millisecond the turn was admitted, and a derived read would call that
     *  turn unanswered for as long as it ran — wrong for the common case, not the rare one. */
    @Test
    fun `a first byte in the same millisecond as admission still counts as answered`() {
        val fast = slot()
        turns.admit(fast, meta("sess-fast"), hash("go"))
        fast.received()

        val turn = turns.list().single()

        assertTrue(turn.silence.seenOutput, "the provider answered in that same millisecond, and that is an answer")
        assertEquals(0L, turn.silence.idleMs, "and nothing has gone quiet yet")
    }
}

/** Turns that start and end one after another while the list is read, enough for a read to land inside an ending. */
private const val ENDING_TURNS = 100_000

/** How many reads must have listed the turn before it ended, so the endings never pass unread. */
private const val READS_INSIDE_A_TURN = 100
