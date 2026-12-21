package splice.core.session

// V4-134, FEATURES.md §6 — HeadEvents: what a head tells the console's stores, at the seams that already hold each
// fact. A head reports through this interface and :app records it, once, in ConsoleEventPublisher. Nothing here
// is a new probe: every call site is a line that already knew the fact — the ready turn's admission, the one
// perf-row emitter, the request that carries a SendMessage or a label query.
//
// ONE INSTANCE PER HEAD, keyed by :app when it builds that head's HeadSeams, so no call site passes
// its head key and none can pass the wrong one.
//
// EVERY METHOD MUST RETURN AT ONCE AND NEVER THROW: they run on the turn path and inside the
// lifecycle lock, and the console is an observer — a slow or broken observer must lose events, never
// stall a turn or a restart.
//
// V4-130 ADDED THREE METHODS, ALL ABSTRACT: messageSent, activityLabel, labelQueryUpstream. None has a
// default no-op body, on purpose: a defaulted method is how a producer forgets a family; an
// implementer of this interface must now say what it does with each fact, even if that is nothing.
//
// WHY IN THIS FILE: HeadSeams.events is the interface's only holder, and every other seam a head is
// built with is declared here; the seam's type sits beside the field that carries it.

public interface HeadEvents {
    /** A turn was admitted and is about to be served or refused with a perf row. Fired for exactly
     *  the turns that end in [turnEnded], so a console can pair the two. [session] is the client's
     *  full session id, or null for a request that carried none. */
    public fun turnStarted(session: String?)

    /** A turn's perf row was written. [perfRowId] is that row's `ts`, the key /api/perf/turns
     *  reports it under (PerfRoutes); [outcome] is the row's outcome tag, verbatim; [session] is the
     *  session [turnStarted] named for the same turn, so a console hears from a session when its turn
     *  ends as well as when it starts. */
    public fun turnEnded(perfRowId: String, outcome: String, session: String?)

    /** V4-130: [session] called SendMessage addressed to [to] (an address or a name, verbatim from the
     *  tool_use input). [toolUseId] is that block's id, unique per call. Reported once per call, from
     *  the request that carries the assistant turn which made it (MessageEdges). */
    public fun messageSent(session: String, to: String, toolUseId: String)

    /** V4-130: the head answered Claude Code's activity side query locally with [action]. [session] is
     *  null for a request that carried no session header. */
    public fun activityLabel(session: String?, action: ActivityAction)

    /** V4-130: a request that looks like the activity side query but did not match its opening went
     *  upstream as an ordinary turn (ActivityLabel.looksLikeSideQuery). Counted so an empty label
     *  history can name a client mismatch instead of reading as an idle session. */
    public fun labelQueryUpstream(session: String?)

    /** [session]'s turn ended clean on the tool calls [toolUseIds], so the client now runs them, for as long as
     *  they take, and answers on its next request. Fired after [turnEnded] for the same turn, and only when the
     *  client was shown a whole answer: a turn it never finished receiving opens nothing. */
    public fun toolsOpened(session: String, toolUseIds: List<String>)

    /** A request from [session] carries the results of [toolUseIds]: the client finished those tools. */
    public fun toolsClosed(session: String, toolUseIds: List<String>)
}

/** The head that reports to nobody: a head built without a console (tests, tools). Production heads
 *  get a real one from HeadServerFactory, and HeadEventsTest fails if a turn stops reaching it. */
public object NoHeadEvents : HeadEvents {
    override fun turnStarted(session: String?): Unit = Unit

    override fun turnEnded(perfRowId: String, outcome: String, session: String?): Unit = Unit

    override fun messageSent(session: String, to: String, toolUseId: String): Unit = Unit

    override fun activityLabel(session: String?, action: ActivityAction): Unit = Unit

    override fun labelQueryUpstream(session: String?): Unit = Unit

    override fun toolsOpened(session: String, toolUseIds: List<String>): Unit = Unit

    override fun toolsClosed(session: String, toolUseIds: List<String>): Unit = Unit
}
