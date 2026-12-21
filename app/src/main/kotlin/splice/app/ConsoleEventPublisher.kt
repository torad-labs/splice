// The heads report activity through this shared publisher; console routes read its stores.
package splice.app

import splice.core.prompt.SlotInstructions
import splice.core.session.HeadEvents
import splice.core.util.WallClock
import splice.head.TurnsHead
import splice.head.live.LiveReplies
import splice.head.turn.LiveTurnsByHead
import splice.head.wire.WireTaps
import splice.sessions.activity.ActivityStores
import splice.sessions.activity.NameHolders
import splice.sessions.activity.SessionActivityPublisher
import splice.sessions.registry.ForegroundTools
import splice.sessions.registry.HeadOfSession
import splice.sessions.registry.SessionsHeard
import splice.usage.budgets.BudgetEnforcement

internal class ConsoleEventPublisher(
    internal val stores: ActivityStores? = null,
    clock: WallClock = WallClock(System::currentTimeMillis),
    /** V4-131: the team-slot resolver every head appends from. Carried here, beside the stores, because
     *  this is the one console object HeadServerFactory already receives for every head. */
    internal val slots: SlotInstructions? = null,
    /** V4-133 review: the budgets the console saves, enforced. Each head's ledger comes from here for
     *  the same reason [slots] does. Null (tests, tools) builds every head with no budget. */
    internal val budgets: BudgetEnforcement? = null,
    /** V4-252: who holds a SendMessage name as its edge is stored, so the edge keeps the session that
     *  held it then. Null (tests, tools) stores every name with none. */
    internal val names: NameHolders? = null,
    /** 2026-10-19: the tools a session is inside, from the wire: a turn that ends clean on tool calls opens them
     *  and the next request answers them, so a session inside one long tool stays heard without any client hook.
     *  Null (tests, tools) tracks none. */
    foreground: ForegroundTools? = null,
) {
    /** V4-239: every head's wire tap, registered by HeadServerFactory as it builds the head and read by
     *  GET /api/heads/{head}/wire. Here for the reason [slots] is: this is the one console object every
     *  head's factory already receives. */
    internal val wires: WireTaps = WireTaps()

    /** A gateway route whose own trace is distinct from the same-key listener's. */
    internal val providerTraces = java.util.concurrent.ConcurrentHashMap<String, TurnsHead>()

    /** V4-319: every head's live turns, registered by HeadServerFactory as it builds the head and read
     *  by the console's live-turn routes, here for the reason [wires] is. */
    internal val liveTurns: LiveTurnsByHead = LiveTurnsByHead()

    /** reply-stream: the daemon's one hub of live replies, keyed by session: HeadServerFactory hands it to every head,
     *  whose turns tap their client frames into it, and GET /api/sessions/{id}/live follows a session through it. One
     *  hub, not one per head, because a session's turns may run on several heads. */
    internal val replies: LiveReplies = LiveReplies()

    private val activity = SessionActivityPublisher(stores, clock, names, foreground, liveTurns::sessions)
    internal val sessionsHeard: SessionsHeard get() = activity.sessionsHeard
    internal val sessionHeads: HeadOfSession get() = activity.sessionHeads

    internal fun forHead(head: String): HeadEvents = activity.forHead(head)
}
