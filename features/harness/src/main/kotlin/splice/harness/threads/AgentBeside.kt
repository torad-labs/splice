// NEW: the agent's call (docs/specs/harness.md, decision 12, Beside the client's calls). One message of the model calls
// a capability's tool and tools of the client's: the client gets its own calls and runs them, while the capability's
// worker runs here. When the client sends its results, its request waits for the capability's, held, and carries them
// beside the client's; a failure that fails closed, or a refusal from a worker that may refuse, refuses that request,
// and the call is left out from then on.
//
// The result is kept on disk as it comes, not when it is asked for: the client's next request may be another daemon's,
// which reads it there, and waits for it while the daemon that works the call still runs.
package splice.harness.threads

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.async
import kotlinx.coroutines.joinAll
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.serialization.json.JsonObject
import splice.core.capability.Capability
import splice.core.failure.Decline
import splice.core.util.Cancellables
import splice.core.util.LogSink
import splice.core.util.SafeFailureText
import splice.harness.agent.AgentTool
import splice.harness.agent.AgentToolPort
import splice.harness.agent.AgentWire
import splice.harness.agent.Answered
import splice.harness.agent.ModelCall
import splice.harness.agent.Settled
import splice.harness.capabilities.CallFor
import splice.harness.capabilities.HeldVoice
import splice.upstream.Waiter
import splice.upstream.codemode.ProcessWaiter
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicInteger

/** What a request's kept calls come to: every result it is owed, or the refusal of the request. */
internal sealed class Owed {
    data class Paid(val matches: List<Match>) : Owed()

    data class Refused(val why: Decline) : Owed()
}

internal class AgentBeside(
    private val capabilities: List<Capability>,
    /** The tools beside the capabilities, which a kept call of one of them is answered by. */
    private val port: AgentToolPort,
    private val records: AgentRecords,
    private val answers: AgentAnswers,
    /** The scope a worker runs in once the turn that called it has ended: the head's harness's own. */
    private val scope: CoroutineScope,
    private val owners: CallOwners,
    private val log: LogSink,
    private val waiter: Waiter = ProcessWaiter(),
) {
    private val wire = AgentWire()

    /** The key covers the client's visible message, which two sessions can have in common. The work is not shared. */
    private data class WorkKey(val session: String, val message: String)

    private val working = ConcurrentHashMap<WorkKey, Working>()

    /** Keeps [call], whose every result is in it, for [session]'s later requests. */
    fun put(session: String, call: KeptCall) {
        records.put(session, call)
    }

    /** Keeps [call] for [session] and starts the work of [asked], the calls it made beside the client's. It returns
     *  once every worker has been asked, or its work has ended without asking it: the client gets its own calls only
     *  then, so the workers run while the client runs them. The record says which daemon works the call, and gets each
     *  result as the work ends. */
    suspend fun start(session: String, call: KeptCall, asked: List<ModelCall>, on: CallFor) {
        val sent = CompletableDeferred<Unit>()
        val left = AtomicInteger(asked.size)
        // no turn holds the work yet: what it says is said once the client's next request waits for it
        val voices = answers.voices(asked, on)
        val owned = call.copy(worker = owners.self)
        records.put(session, owned)
        var kept = false
        val work = scope.async(start = CoroutineStart.LAZY) {
            val settled = answers.settle(asked, on, voices) { if (left.decrementAndGet() == 0) sent.complete(Unit) }
            answers.answered(asked, settled).also { if (it is Answered.Results) kept = keep(session, owned, it.blocks) }
        }
        val key = WorkKey(session, call.key)
        val begun = Working(asked, work, voices)
        working[key] = begun
        work.invokeOnCompletion {
            sent.complete(Unit)
            // the record answers for results it holds; any other end stays here until a request asks for it
            if (kept) working.remove(key, begun)
        }
        work.start()
        sent.await()
    }

    /** Waits, at most [withinMs], until the work of every call here has ended, its results kept for the next daemon. */
    suspend fun finish(withinMs: Long): Boolean =
        withTimeoutOrNull(withinMs) { working.values.map { it.answered }.joinAll() } != null

    /** [matches] with every result made beside the client's that has not come yet, waited for while [on]'s turn is
     *  held, also from the daemon before this one while it still works the call. A missing result is not proof
     *  the tool did nothing, even if the next daemon no longer offers that tool. */
    suspend fun paid(session: String, matches: List<Match>, on: CallFor): Owed {
        val paid = matches.map { match ->
            when (val answered = due(session, match.call, on)) {
                is Answered.Results -> Match(match.at, delivered(session, match.call, answered.blocks))
                is Answered.Refused -> {
                    records.put(session, match.call.copy(leftOut = true))
                    return Owed.Refused(answered.why)
                }
            }
        }
        return Owed.Paid(paid)
    }

    /** What [call] made beside the client's calls came to. */
    private suspend fun due(session: String, call: KeptCall, on: CallFor): Answered {
        val key = WorkKey(session, call.key)
        val work = working[key]
        // work under way here is owed whatever this request is offered: only a lost one looks its tool up again
        if (work != null) {
            return try {
                answers.held(work.asked, on, work.voices) { work.answered.await() }
            } finally {
                // work that ended, failed work too, is not waited for again; work this request left under way is
                if (work.answered.isCompleted) working.remove(key, work)
            }
        }
        val handedOn = handedOn(session, call, on)
        if (handedOn != null) return Answered.Results(handedOn.beside.mapNotNull { it.block })
        val why = if (call.worker == owners.self) ENDED_UNANSWERED else LOST
        val asked = asked(call, on) ?: return Answered.Results(
            call.beside.map { wire.result(it.id, "${it.capability}: $why.", error = true) },
        )
        return answers.answered(asked, asked.map { Settled.Failed(why) })
    }

    /** [call] with the results its record holds, waited for while another daemon still works it: the one this daemon
     *  took over from finishes what it started. Null when they never came. */
    private suspend fun handedOn(session: String, call: KeptCall, on: CallFor): KeptCall? {
        if (!call.waiting) return call
        if (!worked(call)) return kept(session, call)
        val asked = asked(call, on).orEmpty()
        return answers.held(asked, on, answers.voices(asked, on)) {
            var result = kept(session, call)
            while (result == null && worked(call)) {
                waiter.wait(HANDED_ON_POLL_MS)
                result = kept(session, call)
            }
            // its last act may have been to keep the results
            result ?: kept(session, call)
        }
    }

    /** Whether another daemon works [call], and this one's head still waits for it. */
    private fun worked(call: KeptCall): Boolean = !answers.stopped && owners.elsewhere(call.worker)

    /** [call] with [blocks], its results, kept for the requests after this one where its record lacks them. */
    private fun delivered(session: String, call: KeptCall, blocks: List<JsonObject>): KeptCall {
        if (!call.waiting) return call
        val whole = filled(call, blocks)
        if (kept(session, call) == null) records.put(session, whole)
        return whole
    }

    private fun kept(session: String, call: KeptCall): KeptCall? =
        records.of(session)[call.key]?.takeUnless { it.waiting }

    /** Keeps [blocks], the results of [call], where the next daemon reads them too. A disk that fails here costs only
     *  a result a restart has to hand on: this daemon still holds it. Answers whether they were kept. */
    private fun keep(session: String, call: KeptCall, blocks: List<JsonObject>): Boolean =
        Cancellables.runCatchingCancellable { records.put(session, filled(call, blocks)) }
            .onFailure { log("[harness] a call's results could not be kept: ${SafeFailureText.render(it)}\n") }
            .isSuccess

    private fun filled(call: KeptCall, blocks: List<JsonObject>): KeptCall {
        val byId = blocks.associateBy { wire.resultFor(it) }
        return call.copy(beside = call.beside.map { it.copy(block = byId[it.id]) })
    }

    /** The calls [call] made beside the client's, as the model made them; null when a capability among them is no
     *  longer declared. */
    private suspend fun asked(call: KeptCall, on: CallFor): List<ModelCall>? {
        val made = call.messages.lastOrNull()?.let(wire::content).orEmpty().filter(wire::isCall)
            .associateBy { wire.callId(it) }
        val session = on.agentSession()
        val ported = session?.let { port.offer(it).tools }.orEmpty()
        return call.beside.map { result ->
            val capability = capabilities.firstOrNull { it.name == result.capability }
            val offered = ported.firstOrNull { it.name == result.capability }
            val tool = capability?.let { AgentTool.OfCapability(it) }
                ?: offered?.let { AgentTool.OfPort(it, port, checkNotNull(session)) }
                ?: return null
            ModelCall(result.id, tool, made[result.id]?.get(INPUT) ?: JsonObject(emptyMap()))
        }
    }
}

/** The calls one message made beside the client's, their work, and what each says through. */
private data class Working(
    val asked: List<ModelCall>,
    val answered: Deferred<Answered>,
    val voices: List<HeldVoice>,
)

/** why: how often a request looks for a result the daemon before this one is still working on: short against the
 *  seconds such a call takes, and one small file is read. */
private const val HANDED_ON_POLL_MS = 100L

/** why: what the model is told of a call whose worker's run did not outlive a restart of the daemon. */
private const val LOST =
    "its result was lost when splice restarted. The call may have taken effect. Check its status before repeating it"

/** why: and of one this daemon was working that ended with no answer. */
private const val ENDED_UNANSWERED = "its work ended without an answer"
private const val INPUT = "input"
