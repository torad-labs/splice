// The pieces every wake test shares: made-up sessions, endings and conversations, and a seatd that only writes down
// what it was asked. No text here comes from a real conversation.
package splice.app.control.wake

import io.ktor.http.HttpStatusCode
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import splice.app.control.SessionHeadPooled
import splice.app.control.SessionTurnEnded
import splice.app.control.SessionWake
import splice.app.control.SessionWakeObservers
import splice.app.control.SessionWakeOut
import splice.app.control.SessionWakeSetting
import splice.core.config.KnobWords
import splice.core.perf.OutcomeTag
import splice.core.topology.LaunchDoor
import splice.core.util.WallClock
import splice.sessions.http.SessionEnding
import splice.sessions.http.SessionEndingOf
import splice.sessions.note.NoteOutcome
import splice.sessions.note.SessionNoteSender
import splice.sessions.registry.SessionAvailability
import splice.sessions.registry.SessionClient
import splice.sessions.registry.SessionListing
import splice.sessions.registry.SessionProcess
import splice.sessions.registry.SessionRecord
import splice.sessions.registry.SessionRoute
import splice.sessions.registry.SessionSource
import splice.sessions.registry.SessionStatus
import java.nio.file.Files
import java.nio.file.Path

internal const val HEAD = "test"
internal const val STOPPED = 1_000L

/** The model every made-up conversation names, unless a test says otherwise. */
internal const val MODEL = "made-up"

/** How a Claude Desktop session is registered: on a door, with no head of its own. */
private val DOOR = SessionRoute.Door(LaunchDoor("claude", "http://127.0.0.1:1/desktop", null))

internal class FakeSeatd : WakeSender {
    val sent = mutableListOf<Pair<String, String>>()
    val keys = mutableListOf<String>()
    val seats = mutableMapOf<String, Seat>()
    val whileAsked = mutableMapOf<String, Runnable>()
    var answer: WakeAnswer = WakeAnswer.Taken

    /** How long it takes to answer a send. */
    var takesMs = 0L

    /** What it answers for one seat, where that differs. */
    val answers = mutableMapOf<String, WakeAnswer>()

    /** Every message handed over, taken or not. */
    val texts = mutableListOf<Pair<String, String>>()

    override suspend fun seat(session: String): Seat {
        whileAsked[session]?.run()
        return seats[session] ?: Seat.Found(session)
    }

    override suspend fun send(seat: String, key: String, text: String): WakeAnswer {
        keys += key
        texts += seat to text
        delay(takesMs)
        val said = answers[seat] ?: answer
        if (said == WakeAnswer.Taken) sent += seat to text
        return said
    }
}

/** The sessions' own inboxes; one with no answer given has none. */
internal class FakeInboxes : SessionNoteSender {
    val sent = mutableListOf<Pair<String, String>>()
    val answers = mutableMapOf<String, NoteOutcome>()

    override suspend fun send(target: SessionRecord, text: String): NoteOutcome {
        val id = target.sessionId.orEmpty()
        return (answers[id] ?: NoteOutcome.Refused(HttpStatusCode.Conflict, "no inbox"))
            .also { if (it == NoteOutcome.Submitted) sent += id to text }
    }
}

internal class FakeConversations : ConversationEnds {
    val ends = mutableMapOf<String, ConversationEnd>()

    /** What an untold session's conversation says: that it ends at the limit its row names. */
    var otherwise: ConversationEnd? = ConversationEnd(WakeRig.stop(), null)

    override fun read(record: SessionRecord): ConversationEnd? = ends[record.sessionId] ?: otherwise

    override fun keepOnly(sessions: Set<String>) = Unit
}

internal class WakeRig(dir: Path, private val clock: WallClock) {
    val ledger: Path = Files.createDirectories(dir).resolve(SESSION_WAKES_FILE)
    val seatd = FakeSeatd()
    val inboxes = FakeInboxes()
    val conversations = FakeConversations()

    /** Where the ends of conversations are read: the made-up ones, unless a test reads real files. */
    var reads: ConversationEnds = conversations
    val logged = mutableListOf<String>()
    val endings = mutableMapOf<String, SessionEnding>()
    val listed = mutableListOf<SessionRecord>()

    /** Sessions whose head has a login for them, and those whose head says it has none. It cannot say for others. */
    val serving = mutableSetOf<String>()
    val refusing = mutableSetOf<String>()
    var setting = KnobWords.WAKE_ON
    var untouched = SessionTurnEnded { _, _ -> true }
    var pooled = SessionHeadPooled { true }
    var observers = SessionWakeObservers { emptyList() }

    val woken: List<String> get() = seatd.sent.map { it.first }

    /** What the ledger says was done, in order. */
    fun actions(): List<String> = if (Files.notExists(ledger)) {
        emptyList()
    } else {
        Files.readAllLines(ledger).map { it.substringAfter("\"action\":\"").substringBefore('"') }
    }

    /** Stops with the test's scope: a look that outlived a failed assertion would run in virtual time for ever. */
    fun wake(scope: CoroutineScope): SessionWake = built(scope).also { wake ->
        scope.coroutineContext[Job]?.invokeOnCompletion { wake.stop() }
    }

    private fun built(scope: CoroutineScope) = SessionWake(
        StoppedSessions(
            object : SessionSource {
                override fun read() = listed.toList()
                override fun list() = SessionListing(listed)
            },
            SessionEndingOf { endings[it] },
            reads,
            HeadServes { session ->
                when (session.id) {
                    in serving -> HeadStanding.SERVES
                    in refusing -> HeadStanding.HELD
                    else -> HeadStanding.UNKNOWN
                }
            },
            clock,
        ),
        SessionWakeOut(seatd, inboxes, WakeLedger(ledger), SessionWakeSetting { setting }),
        scope,
        { logged += it },
        SessionWakePolicy({ record, at -> untouched.untouched(record, at) }, clock, { pooled.pooled(it) }),
        { observers.observe(it) },
    )

    /** Adds a live session that a limit stopped. */
    fun stopped(id: String, resetMs: Long? = null, atMs: Long = STOPPED, midWork: Boolean = false) {
        listed += session(id)
        endings[id] = limit(resetMs, atMs)
        conversations.ends[id] = ConversationEnd(stop(atMs, midWork), null)
    }

    /** A session past splice whose conversation ends on a limit it met at [atMs], again if it stood at one before. */
    fun limited(id: String, atMs: Long, resetMs: Long? = null, answeredAtMs: Long? = null) {
        live(id)
        val stop = LimitStop(atMs, LimitWords(resetMs), MODEL, midWork = true, asksPerson = false, answeredAtMs)
        val tries = conversations.ends[id]?.refused?.tries.orEmpty().filter { it > (answeredAtMs ?: 0L) } + atMs
        conversations.ends[id] =
            ConversationEnd(stop, answeredAtMs?.let { LastAnswer(MODEL, it) }, MetLimit(MODEL, atMs, resetMs, tries))
    }

    /** A session that answered at [atMs] and stands at no limit. */
    fun answered(id: String, atMs: Long, model: String = MODEL) {
        live(id)
        conversations.ends[id] = ConversationEnd(null, LastAnswer(model, atMs))
    }

    private fun live(id: String) {
        if (listed.none { it.sessionId == id }) listed += session(id)
    }

    companion object {
        fun session(id: String, state: String = "idle", route: SessionRoute = DOOR) = SessionRecord(
            sessionId = id,
            name = null,
            status = SessionStatus(state),
            route = route,
            availability = SessionAvailability.LIVE,
            process = SessionProcess(1, cwd = null, startedAt = null, updatedAt = 1, messagingSocketPath = null),
            client = SessionClient(kind = null, version = "test"),
        )

        fun limit(resetMs: Long?, atMs: Long = STOPPED) =
            SessionEnding(OutcomeTag.PLAN_LIMIT.wire, "one", resetMs, atMs, HEAD)

        fun stop(atMs: Long = STOPPED, midWork: Boolean = false, asks: Boolean = false, answeredAtMs: Long? = null) =
            LimitStop(atMs, LimitWords(null), model = null, midWork, asks, answeredAtMs)
    }
}
