// NEW: server mode (docs/specs/server-mode.md, F3, F4 and F12). What a turn passes before it is relayed, on either
// route the listener serves one on: the Messages route Claude Code speaks, and the chat completions an OpenAI-style client
// asks. The caps are a person's, not a route's, so both take their slots here, and each refuses in its own client's
// error shape (decision 6). An admitted turn is asked again between its rounds (BetweenRounds): a turn whose provider has no server up is a 503 naming its upstreams, which counts toward
// no cap; a turn of a person whose budget, or whose team's, is spent and blocks is a 400 naming that budget (F5), the
// way a head refuses its own spent budget; and a turn past a cap (its person's turns in flight, turns a minute, or
// tokens a minute, F12) is a 429 with `Retry-After`. Before all of them, while splice cannot write its usage ledger,
// every turn is a 500: splice's own failure, never served uncounted (F5). And first, a turn on a command its person
// may not use is a 403 naming the command, and reaches no head (F12).
//
// After the token cap, a turn takes refundable places under `inflight_total` and `inflight_per_person` before it can
// read an upload. A turn past `inflight_total` or `inflight_per_upstream` is answered with `busy_status` and
// `Retry-After`. It spends none of its person's turns a minute until it has an eligible upstream place. While the
// server drains, the listener refuses keyed requests with a 503 and `Retry-After` before any of this is asked.
//
// Both routes open and close a turn here (served), so every turn on either leaves its row in the ledger however it
// ends: refused, relayed to its end, or left by its client.
package splice.server.relay

import io.ktor.http.HttpHeaders
import io.ktor.server.application.ApplicationCall
import splice.core.server.UpstreamRefusal
import splice.core.wire.HttpStatus
import splice.http.RefusalVoice
import splice.server.caller.TurnIdentity
import splice.server.ledger.LedgerTurn
import splice.server.ledger.ROUTE_MESSAGES
import splice.server.pool.PoolModelTurn
import splice.server.profile.HeldPlaces
import splice.server.profile.LimitVerdict
import splice.server.profile.ServerKey
import splice.server.profile.ServerParts
import splice.server.routes.ShareCatalog
internal class TurnAdmission(
    private val parts: ServerParts,
    private val voice: RefusalVoice,
    /** Says a head is not running, in the route's own error shape. */
    private val catalog: ShareCatalog,
    private val watched: WatchedRelay,
) {
    /** A turn on [command] for the authenticated actor's effective owner, arriving on [route]. It takes one of that
     *  owner's slots or is refused. [relay] holds that slot until its answer ends or its client leaves, and however
     *  it ends, leaves its row in the ledger. Its person's next turn waits for that row from the moment the slot is given
     *  back: as its answer's last part is handed to its client's connection (AnswersInFlight), before the client can
     *  have the whole answer and ask again, so a budget or a token cap is never read without it. */
    suspend fun served(
        call: ApplicationCall,
        key: ServerKey,
        command: ServedCommand,
        route: String,
        relay: AdmittedRelay,
    ) {
        val turn = parts.books.turns.arrived(TurnIdentity.of(call, key), command, route)
        try {
            if (authorized(call, turn) && !refusesState(call, turn)) serve(call, turn, relay)
        } finally {
            parts.books.turns.ended(call, turn)
        }
    }

    private suspend fun authorized(call: ApplicationCall, turn: LedgerTurn): Boolean {
        if (turn.command != UnroutedDoor && refusesPerson(call, turn.person, turn.command)) return false
        if (parts.books.turns.recordDelegation(turn)) return true
        turn.failedOwn = true
        voice.refuse(call, HttpStatus.SERVICE_UNAVAILABLE, "the delegated turn cannot be audited")
        return false
    }

    /** Metadata and upgrade notices use the same grant as a turn, without taking a slot. */
    suspend fun refusesAccess(call: ApplicationCall, key: ServerKey, command: ServedCommand): Boolean =
        refusesPerson(call, TurnIdentity.of(call, key).person, command)

    private suspend fun refusesPerson(call: ApplicationCall, person: String, command: ServedCommand): Boolean {
        val forbidden = parts.limits.access.refusal(person, command) ?: return false
        voice.refuse(call, HttpStatus.FORBIDDEN, forbidden)
        return true
    }

    /** State refusals that do not depend on the request body, in their established order. */
    private suspend fun refusesState(call: ApplicationCall, turn: LedgerTurn): Boolean {
        if (!turn.command.running()) {
            // A command of splice's own that is down is splice's failure, never the upstream's (F5).
            turn.failedOwn = true
            catalog.notRunning(call, turn.command.name)
            return true
        }
        val refused = refusal(turn) ?: return false
        refuse(call, refused)
        return true
    }

    private suspend fun serve(call: ApplicationCall, turn: LedgerTurn, relay: AdmittedRelay) {
        if (refusesLimit(call, overTokens(turn.person))) return
        val held = relay.preHeld ?: when (val asked = takePlaces(turn.person)) {
            is LimitVerdict.Admitted -> asked.place
            is LimitVerdict.Refused -> {
                refusesLimit(call, asked)
                return
            }
        }
        val slot = held.intoSlot(turn.answered)
        // Before the body is read: a turn refused for its body gives its places back in time as well.
        parts.limits.load.answers.frees(call, slot)
        try {
            val prepared = relay.prepare() ?: return
            val refused = slot.reserve(turn.command, prepared.model, turn.id) ?: parts.limits.charge(turn.person)
            if (!refusesLimit(call, refused)) {
                turn.between = BetweenRounds(parts, turn.person)
                turn.gone = watched.turn(call, slot) { relay.relay(turn) }
            }
        } finally {
            slot.release()
        }
    }

    /** A pre-parse refusal belongs to the authenticated person and the door, not to an unread model or provider. */
    suspend fun beforeDoor(call: ApplicationCall, key: ServerKey): HeldPlaces? {
        val principal = TurnIdentity.of(call, key)
        return when (val asked = takePlaces(principal.person)) {
            is LimitVerdict.Admitted -> asked.place.also { parts.limits.load.answers.frees(call, it) }
            is LimitVerdict.Refused -> {
                val turn = parts.books.turns.arrived(principal, UnroutedDoor, ROUTE_MESSAGES)
                try {
                    if (authorized(call, turn)) refusesLimit(call, asked)
                } finally {
                    parts.books.turns.ended(call, turn)
                }
                null
            }
        }
    }

    /** Holds refundable places; returns the server place if the person is capped. */
    private fun takePlaces(person: String): LimitVerdict<HeldPlaces> {
        val server = when (val shared = parts.limits.load.begin()) {
            is LimitVerdict.Admitted -> shared.place
            is LimitVerdict.Refused -> return shared
        }
        return when (val own = parts.limits.hold(person)) {
            is LimitVerdict.Admitted -> LimitVerdict.Admitted(HeldPlaces(own.place, server))
            is LimitVerdict.Refused -> {
                server.giveBack()
                own
            }
        }
    }

    private suspend fun refusesLimit(call: ApplicationCall, refused: LimitVerdict.Refused?): Boolean {
        if (refused == null) return false
        refuse(call, Refusal(refused.status, refused.why, refused.retryAfterSeconds))
        return true
    }

    /** An upgrade notice normally bypasses admission; unavailable upstreams still refuse the turn. */
    suspend fun refusesNotice(call: ApplicationCall, key: ServerKey, command: ServedCommand): Boolean {
        val refused = parts.upstreams.externalRefusal() ?: return false
        val forbidden = parts.limits.access.refusal(TurnIdentity.of(call, key).person, command)
        refuse(call, if (forbidden == null) refused.asRefusal else Refusal(HttpStatus.FORBIDDEN, forbidden))
        return true
    }

    private suspend fun refuse(call: ApplicationCall, refused: Refusal) {
        refused.retryAfter?.let { call.response.headers.append(HttpHeaders.RetryAfter, it.toString()) }
        voice.refuse(call, refused.status, refused.why)
    }

    /** Why [turn] is refused before any cap is asked, in the order they are asked, or null when nothing refuses it. */
    private suspend fun refusal(turn: LedgerTurn): Refusal? =
        parts.books.turns.unwritable(turn)?.let { Refusal(HttpStatus.INTERNAL_SERVER_ERROR, it) }
            ?: parts.upstreams.externalRefusal()?.asRefusal
            ?: parts.upstreams.noneUp(turn.command)?.asRefusal
            ?: spent(turn.person)?.let { Refusal(HttpStatus.BAD_REQUEST, it) }

    private val UpstreamRefusal.asRefusal: Refusal
        get() = Refusal(status, message, retryAfterSeconds)

    /** Why [person]'s budget, or their team's, refuses their next turn; null while none blocks. Their turns whose
     *  answers are out and whose rows are still being written are counted first, so a turn never slips past a budget
     *  its last turn spent. */
    private suspend fun spent(person: String): String? {
        if (!parts.books.budgets.holds(person)) return null
        parts.books.turns.settled(person)
        return parts.books.budgets.refusal(person)
    }

    /** Why [person]'s next turn waits on the tokens of their turns that ended in the last minute (F12); null while
     *  those are under their cap, and when nothing caps them. Their turns whose answers are out and
     *  whose rows are still being written are counted first, as a budget's are, so a turn never slips past a cap its
     *  last turn reached. */
    private suspend fun overTokens(person: String): LimitVerdict.Refused? {
        val cap = parts.limits.tokenCap(person) ?: return null
        parts.books.turns.settled(person)
        return parts.books.tokens.refusal(person, cap)
    }
}

/** An admitted turn's relay, run while it holds its slot; a cancel ends it. */
internal fun interface AdmittedRelay {
    suspend fun relay(turn: LedgerTurn)

    /** Reads a body only if needed for placement, while holding refundable places. Null has refused the turn. */
    suspend fun prepare(): TurnPreparation? = ordinaryPreparation

    /** Refundable concurrency places already acquired before body parsing on routes whose target is inside the body. */
    val preHeld: HeldPlaces? get() = null
}

internal data class TurnPreparation(val model: PoolModelTurn?)
internal val ordinaryPreparation = TurnPreparation(model = null)

/** A turn refused with [status], and why. */
private data class Refusal(val status: Int, val why: String, val retryAfter: Long? = null)
