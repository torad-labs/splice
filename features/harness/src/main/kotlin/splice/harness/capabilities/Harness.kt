// NEW: the harness at one head (docs/specs/harness.md, decisions 2, 3, 5 and 6). For each request it decides, once
// for its thread, whether this is the thread's first turn, calls the capabilities whose rules name the request in the
// order splice.toml declares them while the turn is held, and answers with the texts the request carries: the ones
// its thread's capabilities placed, for a first user message that is still the one they were placed in.
package splice.harness.capabilities

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.isActive
import splice.core.capability.Capability
import splice.core.capability.CapabilityFailure
import splice.core.capability.CapabilityTurn
import splice.core.failure.Decline
import splice.core.util.ElapsedClock
import splice.core.util.LogSink
import splice.harness.agent.AgentAsk
import splice.harness.agent.AgentSession
import splice.harness.hook.HookRuns
import splice.harness.hook.HookStarts
import splice.harness.threads.AgentCalls
import splice.harness.threads.AgentEnd
import splice.harness.threads.CapabilityState
import splice.harness.threads.FAILED
import splice.harness.threads.FirstTurn
import splice.harness.threads.HookState
import splice.harness.threads.NEVER_CALLED
import splice.harness.threads.PLACED
import splice.harness.threads.ThreadRecord
import splice.harness.threads.ThreadRecords
import splice.harness.threads.WAITING
import splice.head.port.HarnessEnd
import splice.head.port.HarnessRequest
import splice.head.port.HarnessTurn
import splice.head.port.Held
import splice.head.port.TurnHarness
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicBoolean

/** The capabilities splice.toml declares, at [agent]'s head, over the threads' records, with the seam their calls go
 *  through and the modes' hooks (modes/README.md, "Hooks"). */
internal class Harness(
    private val agent: AgentCalls,
    private val calls: CapabilityCall,
    private val records: ThreadRecords,
    private val log: LogSink,
    private val clock: ElapsedClock,
    private val hooks: HookRuns? = null,
) : TurnHarness {
    private val starts = HookStarts(hooks, records)
    private val rules = CapabilityRules()

    /** The wait each thread's held turn is in, which a second request of the thread or the head's stop ends with the
     *  reason it ended. */
    private val waits = ConcurrentHashMap<String, CompletableDeferred<String>>()

    /** Set while the head stops: no turn is held from then on. */
    private val stopping = AtomicBoolean(false)

    /** The head stops: every held turn stops waiting and goes on as today, and no turn is held from now on. */
    override fun stop() {
        stopping.set(true)
        waits.values.forEach { it.complete(HEAD_STOPPING) }
        agent.stop()
    }

    /** Release pre-turn waits as on a [stop], but let model tool calls already in progress finish. */
    override fun retire() {
        stopping.set(true)
        waits.values.forEach { it.complete(HEAD_STOPPING) }
        agent.retire()
    }

    override suspend fun finish(withinMs: Long): Unit = agent.finish(withinMs)

    /** The head runs again after a stop: turns are held again. */
    override fun started() {
        stopping.set(false)
        agent.started()
    }

    /** [request] is null for a request the harness reads nothing of. The turn is held only where [turn] can be held
     *  (a request that does not stream cannot). */
    override suspend fun around(request: HarnessRequest?, turn: HarnessTurn): HarnessEnd {
        if (request == null) return ruled(null, turn, first = false, start = HookStarts.Start())
        val thread = request.thread
        if (thread == null || !records.firstTurn(thread, request.turn, request.answered)) {
            return decided(request, turn, first = false)
        }
        return try {
            // A refused turn was not the thread's first turn, whatever refused it: the next request is.
            decided(request, turn, first = true).also { end ->
                if (end is HarnessEnd.Refused) records.update(thread) { it.undone() }
            }
        } finally {
            records.decided(thread)
        }
    }

    /** Nothing is called, held or written down here: a count is not a turn. The texts a rule-called capability has
     *  yet to place (a thread's first turn) and what a mode's request hook would rewrite are not known before they
     *  run, so they are not in it (decision 15). */
    override suspend fun adding(request: HarnessRequest, turn: HarnessTurn): HarnessEnd.Go {
        val hash = records.hashOf(request.firstUser)
        val record = request.thread?.let(records::of)
        val texts = record?.let { it.placedFor(hash) + it.hookTextsFor(hash) }.orEmpty()
        return HarnessEnd.Go(texts, sending = agent.adding(request, turn))
    }

    /** What the modes' hooks and the capabilities make of [request], which is its thread's first turn when [first]. */
    private suspend fun decided(request: HarnessRequest, turn: HarnessTurn, first: Boolean): HarnessEnd {
        val session = CallFor(agent.head, turn, request).agentSession()
        val start = session?.let { starts.of(it, request, turn, request.thread, first) } ?: HookStarts.Start()
        if (start.refusal != null) {
            return HarnessEnd.Refused(Decline.ModeRefused(start.refusedBy ?: "a mode", start.refusal))
        }
        val ruled = ruled(request, turn, first, start)
        return if (ruled is HarnessEnd.Go) asked(start, ruled, request, turn, session) else ruled
    }

    /** The turn as the modes' request hooks leave it: the model a session-start hook chose and the body a request hook
     *  rewrote, or the refusal one made. */
    private suspend fun asked(
        start: HookStarts.Start,
        ruled: HarnessEnd.Go,
        request: HarnessRequest,
        turn: HarnessTurn,
        session: AgentSession?,
    ): HarnessEnd {
        val end = when (val end = agent.around(request, turn)) {
            is AgentEnd.Refused -> return HarnessEnd.Refused(end.why)
            is AgentEnd.Go -> end
        }
        val hooked = hooks?.request(session, turn.sending, end.sending, start.model)
            ?: HookRuns.Hooked(end.sending, null, null)
        if (hooked.refusal != null) {
            return HarnessEnd.Refused(Decline.ModeRefused(hooked.refusedBy ?: "a mode", hooked.refusal))
        }
        val rounds = hooks?.wrapRounds(session, end.rounds, AgentAsk(hooked.body ?: turn.sending, turn)) ?: end.rounds
        return ruled.copy(sending = hooked.body?.takeUnless { it === turn.sending }, rounds = rounds)
    }

    /** What the capabilities called by rule make of [request]. */
    private suspend fun ruled(
        request: HarnessRequest?,
        turn: HarnessTurn,
        first: Boolean,
        start: HookStarts.Start,
    ): HarnessEnd {
        val thread = request?.thread ?: return HarnessEnd.Go(emptyList())
        val ended = CompletableDeferred<String>()
        // A second request of the thread ends the wait of the first, one about to begin included: neither places
        // anything, both go on as today.
        waits.put(thread, ended)?.complete(SUPERSEDED)
        return try {
            called(CallFor(agent.head, turn, request), thread, first, start, ended)
        } finally {
            waits.remove(thread, ended)
        }
    }

    /** Calls the capabilities due for [on], the request of [thread], until its wait is [ended]. */
    private suspend fun called(
        on: CallFor,
        thread: String,
        first: Boolean,
        start: HookStarts.Start,
        ended: CompletableDeferred<String>,
    ): HarnessEnd {
        val request = on.request
        val turn = on.turn
        val hash = records.hashOf(request.firstUser)
        // The capabilities whose rules name the request, in the order splice.toml declares them.
        val named = if (turn.holdable && !stopping.get()) {
            agent.capabilities
                .filter { turn.toolPolicy?.isToolAllowed(it.call.tool?.name ?: it.name) != false }
                .filter { rules.names(it, agent.head, request, first) }
        } else {
            emptyList()
        }
        val skipped = notCalled(named, on)
        val due = named.filter { it.name !in skipped }
        if (first) records.update(thread) { taken(it, due, hash, start.states) }
        val refused = if (due.isEmpty()) null else held(thread, due, on, ended)
        if (refused != null) return HarnessEnd.Refused(refused)
        val notes = skipped.map { (name, why) -> "$name: $why" }
        return HarnessEnd.Go(records.of(thread).placedFor(hash) + start.contexts, skipped = notes)
    }

    /** The capabilities among [named] that are not called for [on] though their rules name it, each with the reason,
     *  which the log keeps with the whole session id, so the turn's own record can be found from it (decision 9). */
    private suspend fun notCalled(named: List<Capability>, on: CallFor): Map<String, String> =
        named.mapNotNull { capability -> calls.notCalled(capability, on)?.let { capability.name to it } }.toMap().also {
            it.forEach { (name, why) ->
                log("[${agent.head}] capability $name was not called (session ${on.request.sessionId}): $why\n")
            }
        }

    /** The thread's first turn has come: the hash of its first message, and each capability's state, written down
     *  before any is called. */
    private fun taken(
        record: ThreadRecord,
        due: List<Capability>,
        hash: String?,
        hooks: List<HookState>,
    ): ThreadRecord {
        val firsts = agent.capabilities.filter {
            it.call.byRule && it.call.rule.turn == CapabilityTurn.FIRST && it.onFor(agent.head)
        }
        val states = firsts.map { CapabilityState(it.name, if (it in due) WAITING else NEVER_CALLED) }
        val taken = record.copy(first = FirstTurn.TAKEN, firstHash = hash, hooks = record.hooks + hooks)
        return states.fold(taken) { acc, state -> acc.with(state) }
    }

    /** Holds the turn while the capabilities [due] run; the refusal one of them makes of it, if any. */
    private suspend fun held(
        thread: String,
        due: List<Capability>,
        on: CallFor,
        ended: CompletableDeferred<String>,
    ): Decline? {
        val startedMs = clock()
        val failures = mutableListOf<String>()
        on.turn.hold()
        if (stopping.get()) ended.complete(HEAD_STOPPING)
        return try {
            runAll(thread, due, on, ended, failures)
        } finally {
            on.turn.release(Held(due.map { it.name }, clock() - startedMs, failures.toList()))
        }
    }

    /** Calls each capability in turn, until one refuses the turn; null when the turn goes on. A wait ended by a
     *  second request of the thread, by the head stopping or by the client leaving leaves the rest uncalled and places
     *  nothing. Each capability whose work failed or was stopped goes into [failures] with its reason. */
    private suspend fun runAll(
        thread: String,
        due: List<Capability>,
        on: CallFor,
        ended: CompletableDeferred<String>,
        failures: MutableList<String>,
    ): Decline? {
        for (capability in due) {
            // The held turn says the capability's own message as its work starts, then each progress line it sends.
            val voice = calls.voice(capability, on).also { it.heldBy(on.turn) }
            val end = try {
                raced(capability, on, ended, voice)
            } catch (cancelled: CancellationException) {
                // The turn itself was cancelled: a held turn is kept through a head's stop, so its client left.
                failures += stopped(thread, due, capability, on, if (stopping.get()) HEAD_STOPPING else CLIENT_LEFT)
                throw cancelled
            }
            if (end == null) {
                failures += stopped(thread, due, capability, on, if (ended.isCompleted) ended.await() else CUT_SHORT)
                return null
            }
            if (end is CallEnd.Failed) failures += "${capability.name}: ${end.why}"
            val refusal = settle(thread, capability, end, on)
            if (refusal != null) return refusal
        }
        return null
    }

    /** The wait on [capability] ended for [why] before its work did: every capability of [due] is marked as failed,
     *  and the log names the whole session, so the turn's own record can be found from it. Answers the failure. */
    private fun stopped(
        thread: String,
        due: List<Capability>,
        capability: Capability,
        on: CallFor,
        why: String,
    ): String {
        due.forEach { mark(thread, it, CapabilityState(it.name, FAILED)) }
        log("[${agent.head}] capability ${capability.name} stopped waiting (session ${on.request.sessionId}): $why\n")
        return "${capability.name}: $why"
    }

    /** The capability's end, or null when the wait was ended first. */
    private suspend fun raced(
        capability: Capability,
        on: CallFor,
        ended: CompletableDeferred<String>,
        voice: HeldVoice,
    ): CallEnd? = coroutineScope {
        val work = async { calls.call(capability, on, voice) }
        val stop = async { ended.await() }
        try {
            kotlinx.coroutines.selects.select {
                work.onAwait { it }
                stop.onAwait { null }
            }
        } catch (cancelled: CancellationException) {
            if (currentCoroutineContext().isActive) null else throw cancelled
        } finally {
            work.cancel()
            stop.cancel()
        }
    }

    /** Records [end] for [capability] and answers the refusal it makes of the turn, if any. */
    private fun settle(thread: String, capability: Capability, end: CallEnd, on: CallFor): Decline? {
        val name = capability.name
        val session = on.request.sessionId
        return when (end) {
            is CallEnd.Placed -> null.also { mark(thread, capability, CapabilityState(name, PLACED, end.text)) }
            CallEnd.Passed -> null.also { mark(thread, capability, CapabilityState(name, NEVER_CALLED)) }
            is CallEnd.Refused -> Decline.CapabilityRefused(name, end.reason).also {
                log("[${agent.head}] capability $name refused a turn (session $session): ${end.reason}\n")
            }
            is CallEnd.Failed -> failed(thread, capability, end, on)
        }
    }

    /** A capability's work failed: closed, the turn is refused; open, it goes on without it, saying so where the work
     *  has words for that. */
    private fun failed(thread: String, capability: Capability, end: CallEnd.Failed, on: CallFor): Decline? {
        val name = capability.name
        val session = on.request.sessionId
        if (capability.limits.onFailure == CapabilityFailure.CLOSED) {
            log("[${agent.head}] capability $name failed: ${end.why}; the turn is refused (session $session)\n")
            return Decline.CapabilityFailed(name, end.why)
        }
        log("[${agent.head}] capability $name failed: ${end.why}; the turn goes on without it (session $session)\n")
        end.stopped?.let { on.turn.saysUntilAnswered(it, capability.notice.color) }
        mark(thread, capability, CapabilityState(name, FAILED))
        return null
    }

    /** A capability called on every turn keeps no state in the thread; one called on its first turn does. */
    private fun mark(thread: String, capability: Capability, state: CapabilityState) {
        if (capability.call.rule.turn == CapabilityTurn.FIRST) records.update(thread) { it.with(state) }
    }
}

/** why: what the log says ended a wait. */
private const val SUPERSEDED = "a later request of the thread came"
private const val HEAD_STOPPING = "the head is stopping"
private const val CUT_SHORT = "its work was cut short"
private const val CLIENT_LEFT = "the client left"
