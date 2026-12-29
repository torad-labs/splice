// NEW: Oct 10, 2026 — split from SessionsWiring for the push gate (Concentration), and kept out of mount, which is at
// its package ceiling: the per-session facts the daemon reads off each book's perf rows as they are appended, the turn
// count and how the newest request ended, for /api/sessions rows.
package splice.app.control

import splice.accounts.pool.HeadAccountView
import splice.app.control.wake.HeadStanding
import splice.app.control.wake.StoppedSession
import splice.client.resume.ModelMoves
import splice.core.perf.OutcomeTag
import splice.core.perf.OutcomeTags
import splice.core.util.HandledFailures
import splice.core.util.WallClock
import splice.mods.sessions.HeadlessSessionRows
import splice.mods.sessions.SessionLabels
import splice.sessions.http.SessionAccountOf
import splice.sessions.http.SessionEnding
import splice.sessions.http.SessionEndingOf
import splice.sessions.http.SessionEndingRecovery
import splice.sessions.http.SessionRowFacts
import splice.sessions.http.SessionServedOf
import splice.sessions.http.SessionTurnCount
import splice.sessions.http.SessionTurnsOf
import splice.sessions.http.SessionWindowOf
import splice.sessions.registry.HeadlessSessionSource
import splice.sessions.registry.SessionSource
import java.io.IOException
import java.util.concurrent.TimeUnit

internal class SessionPerfFacts(
    private val heads: Map<String, ManagedHead>,
    /** Every book a session's turns are written into: the heads' and the gateway providers'. */
    private val books: LiveBooks,
    private val ports: SessionMountPorts,
    private val clock: WallClock = WallClock(System::currentTimeMillis),
) {
    /** Add served launches to the HTTP listing, without adding them to the registry or durable history. */
    fun listingSource(registry: SessionSource): SessionSource =
        HeadlessSessionSource(registry, HeadlessSessionRows { ports.modLaunches })

    /** The row's facts share these sources; each callback still reads its live port at call time. */
    fun rowFacts(accountOf: SessionAccountOf, moves: ModelMoves): SessionRowFacts = SessionRowFacts(
        accountOf = accountOf,
        turnsOf = turnsOf(),
        endingOf = endingOf(),
        servedOf = servedOf(moves),
        windowOf = SessionWindowOf { record ->
            // A gateway session's status line leaves its window with the provider that ran its turns (StatuslineHeads).
            record.sessionId?.let { books.servedBy(it)?.windows?.windowFor(it) }
                ?: record.head?.let(heads::get)?.statusline?.clientWindows?.windowFor(record.sessionId)
        },
        labelsOf = SessionLabels { ports.modLaunches },
    )

    /** Every book's per-session accumulator, summed, because a session that moved heads, or whose door turns named
     *  models of two providers, has rows on both and one count would read as the whole of it. The combined start is
     *  the LATEST of the books that contributed (SessionTurnCount): the sum covers the session only where every one
     *  of those counters was already running when it began, so the conservative start is the honest
     *  one. A book with no counted row for the session contributes nothing and does not move the
     *  start, and no total anywhere leaves the row's `turns` absent rather than zero. */
    fun turnsOf(): SessionTurnsOf = SessionTurnsOf { id ->
        val counted = books.all().values
            .mapNotNull { it.perf?.sessionTotals }
            .mapNotNull { store -> store.totalFor(id) }
        if (counted.isEmpty()) {
            null
        } else {
            SessionTurnCount(
                turns = counted.sumOf { total -> total.models.values.sumOf { it.turns } },
                fromMs = counted.maxOf { it.fromMs },
            )
        }
    }

    /** How the session's newest request ended, newest across every book, and only when that ending holds the session
     *  back until something changes: a plan window or every account spent (At limit), or no credential (Signed
     *  out), or splice re-sent it until it gave up: the provider kept failing, or the turn ran past its cap.
     *  A burst 429 passes on its own, so it is not one, and neither is a spent window whose reset has already
     *  come: the limit it names is over, so the session reads as it is, not At limit. */
    private val holdingEndings =
        setOf(
            OutcomeTag.PLAN_LIMIT,
            OutcomeTag.ALL_ACCOUNTS_EXHAUSTED,
            OutcomeTag.AUTH_MISSING,
            OutcomeTag.UPSTREAM_FAILED,
            OutcomeTag.TURN_CAP,
        )
            .mapTo(HashSet()) { it.wire }

    fun endingOf(includeExpired: Boolean = false): SessionEndingOf = SessionEndingOf { id ->
        books.all().mapNotNull { (key, book) ->
            book.perf?.sessionEndings?.endingFor(id)?.let { key to it }
        }
            .maxByOrNull { (_, ended) -> ended.ts }
            ?.takeUnless { (_, ended) -> OutcomeTags.isClean(ended.outcome) }
            ?.takeIf { (_, ended) -> holdsSession(ended) }
            ?.let { (head, ended) -> ending(head, ended) }
            ?.takeIf { ending ->
                includeExpired || (ending.resumeAtMs ?: ending.resetMs)?.let { it > clock() } != false
            }
    }

    private fun holdsSession(ended: splice.head.perf.SessionEnding): Boolean {
        val restart = ended.outcome == OutcomeTag.RESTARTED.wire && ended.resumeEpochSeconds != null
        return ended.outcome in holdingEndings || ended.resetEpochSeconds != null || restart
    }

    /** The same persisted reset feeds the row and the session wake after restart. */
    fun ending(head: String, ended: splice.head.perf.SessionEnding): SessionEnding {
        val resetMs = ended.resetEpochSeconds?.takeUnless {
            OutcomeTags.isClean(ended.outcome) || ended.outcome == OutcomeTag.CLIENT_ABORT.wire ||
                ended.outcome == OutcomeTags.error("stopped")
        }?.let(TimeUnit.SECONDS::toMillis)
        val account = ended.account?.let { ports.claudeLogins?.accountLabel(head, it) ?: it }
        val resumeMs = ended.resumeEpochSeconds?.takeIf { ended.outcome == OutcomeTag.RESTARTED.wire }
            ?.let(TimeUnit.SECONDS::toMillis)
        return SessionEnding(
            ended.outcome,
            account,
            resetMs,
            ended.ts,
            head,
            ended.retries,
            SessionEndingRecovery(ended.runSince, resumeMs),
        )
    }

    /** Whether a login of the head or provider that turned [stopped] away can take it up now. One without a pool cannot
     *  say. */
    fun standing(stopped: StoppedSession): HeadStanding {
        val book = stopped.ending.head?.let(books.all()::get)
        val row = book?.perf?.sessionEndings?.endingFor(stopped.id)
        // a stop that only the conversation shows has no row of its own: the model it names is the one refused
        val model = row?.takeIf { it.ts == stopped.ending.atMs }?.model ?: stopped.stop?.model ?: row?.model
        val logins = book?.accounts?.view(stopped.id)?.accounts.orEmpty()
        return when {
            logins.isEmpty() -> HeadStanding.UNKNOWN
            logins.any { serves(it, model) } -> HeadStanding.SERVES
            else -> HeadStanding.HELD
        }
    }

    /** One that is available, reads no window full, is not held for the model the session was refused, and has not been
     *  refused since it last worked: a refusal, or a block until its owner acts, outlasts the hold that keeps the login
     *  out of selection, so such a login reads as available again while its provider still refuses it. */
    private fun serves(login: HeadAccountView, model: String?): Boolean =
        login.available && login.credential.ownerBlock == null && !login.credential.unproven &&
            login.quota.readsFull == null && login.quota.holds.models.none { it.model == model }

    /** Each book's published endings, with the same key and account projection the row reads. */
    fun observe(listener: SessionWakeEvent): List<AutoCloseable> = books.all().mapNotNull { (key, book) ->
        book.perf?.sessionEndings?.observe { tag, ended ->
            listener.ended(tag, ending(key, ended))
        }
    }

    /** The model splice last served the session, newest across every book, unless Continue on moved it since: then
     *  the model it moved onto, which serves its next request. Both are splice's own records, so this holds with
     *  reading Claude Code conversations off. */
    fun servedOf(moves: ModelMoves): SessionServedOf = SessionServedOf { id ->
        val served = books.all().values
            .mapNotNull { it.perf?.sessionEndings?.endingFor(id) }
            .filter { it.model != null }
            .maxByOrNull { it.ts }
        // an unreadable moves file leaves what splice served standing; the transcript route reports that file's failure
        val made = try {
            moves.of(id)
        } catch (failure: IOException) {
            HandledFailures.record("control.session_perf_facts.read_model_moves", failure)
            emptyList()
        }
        val moved = made.filter { it.model.isNotBlank() }.maxByOrNull { it.movedAt }
        if (moved != null && moved.movedAt > (served?.ts ?: Long.MIN_VALUE)) moved.model else served?.model
    }
}
