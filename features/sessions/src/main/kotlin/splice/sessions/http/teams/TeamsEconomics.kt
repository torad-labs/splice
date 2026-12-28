// NEW: V4-160 — the team economics, moved verbatim out of TeamsRoutes.kt (concentration, 2026-09-18).
// TeamsRoutes.kt's header states what the economics count and why.
//
// PLAN WINDOWS (Oct 13, 2026; web-console §4.13 "Team tracking ... plan window use").
// Beside the lifetime figures, each slot carries what its sessions moved on a plan account over the trailing 5 hours
// and 7 days, the two windows Usage reads a plan over, by command and account. These count from the perf session
// tag as the lifetime does, and from before the team was made too, since a window is the plan's and not the team's.
// The console puts the provider's own used percent for that account beside them; splice never divides one by the other.
//
// THE WEEK (Nov 19, 2026; console-night-deck, the Teams page's 7-day figures). Each slot also carries `week`: its
// requests over the trailing 7 days since its session joined, the tokens they moved and what they come to at API
// prices, a plan's requests priced too, since the page reads it as the work's API value and never as money paid.
package splice.sessions.http.teams

import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonObjectBuilder
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import splice.core.model.TokenBuckets
import splice.core.model.TurnBill
import splice.core.model.TurnPrice
import splice.core.perf.PerfKeys
import splice.core.perf.SESSION_TAG_CHARS
import splice.core.topology.DOOR_SEGMENT
import splice.sessions.projects.SessionHead
import splice.sessions.projects.SessionPerfRow
import splice.sessions.teams.Team
import splice.sessions.teams.TeamSlot

/** The two windows a plan is read over, as Usage names them. */
private enum class PlanWindow(val key: String, val millis: Long) {
    FIVE_HOURS("5h", 5L * 60L * 60L * 1000L),
    SEVEN_DAYS("7d", 7L * 24L * 60L * 60L * 1000L),
}

/** One slot's use of one plan account through one command, over one window. */
private data class PlanUseKey(val slot: String, val window: PlanWindow, val head: String, val account: String?)

/** Requests and the tokens they moved, every bucket summed as the lifetime tokens figure is. */
private class PlanUse {
    var turns: Long = 0L
        private set
    var tokens: Long = 0L
        private set

    fun add(moved: Long) {
        turns += 1
        tokens += moved
    }
}

/** Lifetime economics across the team's named heads and gateway providers, and plan windows ending at [now]. */
internal class TeamEconomics(
    private val team: Team,
    private val heads: Map<String, SessionHead>,
    private val now: Long = System.currentTimeMillis(),
) {
    /** Every member, and every one that left: what a member cost stays on the team after it leaves (spec §14). */
    private val members = team.slots + team.left.map { it.slot }
    private val heldBy = buildMap<String, Held> {
        for (slot in members) {
            for (id in held(slot)) {
                val owner = Held(slot, joined(slot, id))
                putIfAbsent(id, owner)
                putIfAbsent(id.take(SESSION_TAG_CHARS), owner)
            }
        }
    }
    private val bySlot = members.associate { it.id to PerfTally() }
    private val weekBySlot = members.associate { it.id to PerfTally() }
    private val planUse = LinkedHashMap<PlanUseKey, PlanUse>()
    private var oldest: Long? = null

    /** A session's member and when it joined that member: its turns count from then. */
    private data class Held(val slot: TeamSlot, val joined: Long)

    fun json(gateway: TeamGatewayBooks? = null): JsonObject {
        // A door slot's selector is only its starting model. A provider and a head with the same key share one file.
        val providers = if (heldBy.values.any { it.slot.head == DOOR_SEGMENT }) {
            gateway?.invoke(heldBy.keys).orEmpty()
        } else {
            emptyMap()
        }
        val keys = members.mapTo(linkedSetOf()) { it.head } + providers.keys
        keys.forEach { key -> (providers[key] ?: heads[key])?.let { tally(key, it) } }
        return buildJsonObject {
            put("oldest_turn_epoch_millis", oldest)
            put(
                "slots",
                buildJsonArray {
                    bySlot.forEach { (slot, tally) ->
                        add(
                            tally.json {
                                it.put("slot", slot)
                                // only a member that left carries it, so a member's row reads as it always did
                                team.left.firstOrNull { gone -> gone.slot.id == slot }?.at
                                    ?.let { at -> it.put("left_epoch_millis", at) }
                                it.put("plan_windows", windowsOf(slot))
                                it.put("week", weekBySlot.getValue(slot).json { })
                            },
                        )
                    }
                },
            )
        }
    }

    /** Every session [slot] ever held, the current one included. */
    private fun held(slot: TeamSlot): List<String> = slot.sessionsHistory + listOfNotNull(slot.session)

    /** When [session] joined [slot]: "since joining" is each member's own join, so a session bound later does not bring
     *  its earlier requests (§14). One bound before joins were kept reads from the
     *  team's creation, as before. */
    private fun joined(slot: TeamSlot, session: String): Long = slot.joinedAt[session] ?: team.createdAt

    /** A legacy command and the gateway can write to the same file but use different rate cards. */
    private class Billing(head: SessionHead) {
        val price = TurnPrice(head.catalog)
        val plans = head.plans
    }

    /** The team's lifetime starts at its creation: a turn before it is no team's turn, even one a
     *  later-bound session made. The cutoff is also what keeps this read bounded now that the perf
     *  history reaches back through the archive (PerfRowsFileSource skips generations older than it);
     *  a team made before teams recorded a creation time reads from 0, as it always did. The read reaches
     *  back the longest plan window too, which a lifetime turn never counts from. */
    private fun tally(key: String, head: SessionHead) {
        val from = minOf(team.createdAt, now - PlanWindow.SEVEN_DAYS.millis)
        val window = head.perfRows?.window(from) ?: return
        oldest = listOfNotNull(oldest, window.oldestHeldTs ?: window.rows.minOfOrNull { it.ts }).minOrNull()
        val billing = Billing(head)
        val named = heads[key]?.takeUnless { it === head }?.let(::Billing) ?: billing
        for (row in window.rows) {
            val held = row.session?.let(heldBy::get) ?: continue
            if (row.fields[PerfKeys.LOCAL_STEP] != 1L) {
                count(key, if (held.slot.head == key) named else billing, held, row)
            }
        }
    }

    private fun count(key: String, billing: Billing, held: Held, row: SessionPerfRow) {
        val slot = held.slot.id
        val onPlan = billing.plans(row.account)
        if (row.ts < held.joined && !onPlan) return
        val buckets = TurnBill.total(row.fields)
        if (row.ts >= held.joined) {
            val amount = billing.price.usd(row.model, row.fields, row.ts)
            bySlot.getValue(slot).add(buckets, amount, onPlan)
            // The week shows the same request's API value, whoever paid.
            if (row.ts >= now - PlanWindow.SEVEN_DAYS.millis) weekBySlot.getValue(slot).add(buckets, amount)
        }
        if (!onPlan) return
        val moved = buckets.requestInput + buckets.output
        for (window in PlanWindow.entries) {
            if (row.ts >= now - window.millis) {
                planUse.getOrPut(PlanUseKey(slot, window, key, row.account)) { PlanUse() }.add(moved)
            }
        }
    }

    /** [slot]'s plan use, the 5-hour window first, as the console draws it. */
    private fun windowsOf(slot: String): JsonArray = buildJsonArray {
        planUse.filterKeys { it.slot == slot }.entries.sortedBy { it.key.window.ordinal }.forEach { (use, tally) ->
            add(
                buildJsonObject {
                    put("window", use.window.key)
                    put("head", use.head)
                    put("account", use.account)
                    put("turns", tally.turns)
                    put("tokens", tally.tokens)
                },
            )
        }
    }
}

/** How a tally's JSON names the slot it covers. */
internal fun interface TallyLabel {
    operator fun invoke(into: JsonObjectBuilder)
}

/** Turns, token buckets and dollars over perf rows, each row priced against its own head's catalog
 *  with the SessionCost arithmetic. A turn whose model has no rate card adds no dollars and is counted
 *  in [unpricedTurns] instead: V4-221's rule, the console's costOf. */
internal class PerfTally {
    var turns: Long = 0L
        private set

    /** Counted turns whose model had no rate card, so their dollars are not in [costUsd]. */
    var unpricedTurns: Long = 0L
        private set

    /** Counted turns that moved any tokens at all: a refused or cut turn moves none and belongs to no money share. */
    var movedTurns: Long = 0L
        private set

    /** The moved turns that were priced, so "dollars for N" counts exactly the requests those dollars cover. */
    var pricedMovedTurns: Long = 0L
        private set
    private var input = 0L
    private var cacheRead = 0L
    private var cacheWrite = 0L
    private var output = 0L
    private var usd = 0.0

    /** Moved turns an account with a plan carried: they are counted in [unpricedTurns] and never in [pricedMovedTurns],
     *  because a plan covered them. */
    var planTurns: Long = 0L
        private set

    /** The priced turns' dollars, or null when there are turns and none was priced. V4-264: one turn
     *  on a model with no card (the client's haiku call) left take 3's lead with no figure at all. */
    val costUsd: Double? get() = usd.takeUnless { turns > 0L && unpricedTurns == turns }

    fun add(buckets: TokenBuckets, amount: Double?, onPlan: Boolean = false) {
        turns += 1
        input += buckets.input
        cacheRead += buckets.cacheRead
        cacheWrite += buckets.cacheWrite
        output += buckets.output
        val moved = buckets.requestInput + buckets.output > 0L
        file(amount, moved, onPlan)
        if (moved) {
            movedTurns += 1
            if (amount != null && !onPlan) pricedMovedTurns += 1
        }
    }

    /** A plan covered the request: its dollars are a value, never a cost, and it stays out of the priced share. */
    private fun file(amount: Double?, moved: Boolean, onPlan: Boolean) {
        when {
            onPlan -> {
                unpricedTurns += 1
                if (moved) planTurns += 1
            }
            amount == null -> unpricedTurns += 1
            else -> usd += amount
        }
    }

    fun json(label: TallyLabel): JsonObject = buildJsonObject {
        label(this)
        put("turns", turns)
        put(
            "tokens",
            buildJsonObject {
                put("input", input)
                put("cache_read", cacheRead)
                put("cache_write", cacheWrite)
                put("output", output)
            },
        )
        put("cost_usd", costUsd)
        put("plan_turns", planTurns)
        put("moved_turns", movedTurns)
        put("priced_moved_turns", pricedMovedTurns)
    }
}
