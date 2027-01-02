// NEW: the agent's call (docs/specs/harness.md, decisions 6 and 12). The calls one message of the model made of the
// capabilities' tools, worked while the turn is held, and what they come to: the text each worker returned as the
// call's result, a failure the model is told of where the capability fails open, or a refusal of the turn where it
// fails closed or its worker may refuse and did.
package splice.harness.threads

import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.serialization.json.JsonElement
import splice.core.capability.Capability
import splice.core.util.ElapsedClock
import splice.core.util.LogSafe
import splice.core.util.LogSink
import splice.harness.agent.AgentResults
import splice.harness.agent.AgentTool
import splice.harness.agent.Answered
import splice.harness.agent.ModelCall
import splice.harness.agent.Settled
import splice.harness.agent.ToolBounds
import splice.harness.capabilities.CallFor
import splice.harness.capabilities.CapabilityCall
import splice.harness.capabilities.HeldVoice
import splice.harness.hook.HookRuns
import splice.harness.workers.WorkerEnd
import splice.harness.workers.WorkerPosted
import splice.head.port.Held
import java.util.concurrent.atomic.AtomicBoolean

/** What a held turn waits for. */
internal fun interface HeldWork<T> {
    suspend operator fun invoke(): T
}

internal class AgentAnswers(
    private val head: String,
    private val calls: CapabilityCall,
    private val stops: AgentStops,
    private val log: LogSink,
    private val clock: ElapsedClock,
    private val scope: CoroutineScope,
    private val hooks: HookRuns? = null,
) {
    private val results = AgentResults(head, log)
    private val bounds = ToolBounds(head, scope, log)

    /** Whether the head has stopped ([AgentStops.stopped]). */
    val stopped: Boolean get() = stops.stopped

    /** Works [asked] for the turn [on] names while it is held, and answers what they come to. */
    suspend fun answer(asked: List<ModelCall>, on: CallFor): Answered {
        val voices = voices(asked, on)
        val startedMs = clock()
        try {
            return answered(asked, held(asked, on, voices) { settle(asked, on, voices) })
        } finally {
            // The turn's row says how many calls splice answered in it and how long it waited for them (decision 15).
            on.turn.toolsWorked(asked.size, clock() - startedMs)
        }
    }

    /** What each call of [asked] says through, on the turn that holds it: its capability's message, then its worker's
     *  progress (decision 7). */
    fun voices(asked: List<ModelCall>, on: CallFor): List<HeldVoice> = asked.map { call ->
        when (val tool = call.tool) {
            is AgentTool.OfCapability -> calls.voice(tool.capability, on)
            is AgentTool.OfPort -> HeldVoice(tool.label, PORT_COLOR)
        }
    }

    /** Runs [work] with [on]'s turn held, where it can be, saying the capabilities of [asked] held it; while it holds,
     *  the turn says what [voices] say. */
    suspend fun <T> held(asked: List<ModelCall>, on: CallFor, voices: List<HeldVoice>, work: HeldWork<T>): T {
        if (!on.turn.holdable) return work()
        val startedMs = clock()
        on.turn.hold()
        voices.forEach { it.heldBy(on.turn) }
        try {
            return work()
        } finally {
            on.turn.release(Held(asked.map { it.tool.label }.distinct(), clock() - startedMs))
        }
    }

    /** Each call's work, all at once, each within its own time limit, each speaking through its own of [voices]; every
     *  one stopped when the head stops, but allowed to finish over a handover. [posted] hears each request sent
     *  or settled without dispatch, so an unstarted call never delays delivery of the client's own tools. */
    suspend fun settle(
        asked: List<ModelCall>,
        on: CallFor,
        voices: List<HeldVoice>,
        posted: WorkerPosted = WorkerPosted { },
    ): List<Settled> = coroutineScope {
        asked.zip(voices).map { (call, voice) ->
            async {
                val reported = AtomicBoolean()
                val sent = WorkerPosted { if (reported.compareAndSet(false, true)) posted.posted() }
                try {
                    stops.raced(call.tool) { settled(call, on, voice, sent) }
                } finally {
                    sent.posted()
                }
            }
        }.awaitAll()
    }

    private suspend fun settled(asked: ModelCall, on: CallFor, voice: HeldVoice, posted: WorkerPosted): Settled {
        val capability = (asked.tool as? AgentTool.OfCapability)?.capability
        val name = capability?.call?.tool?.name ?: asked.tool.name
        if (on.turn.toolPolicy?.isToolAllowed(name) == false) {
            return Settled.Refused("Tool '$name' is disallowed by active session tool-surface policy.")
        }
        val session = on.agentSession()
        val effective = when (val before = applyBefore(session, asked)) {
            is HookRuns.ToolBefore.Refused -> return Settled.Refused(before.reason)
            is HookRuns.ToolBefore.Go -> asked.copy(input = before.input)
        }
        currentCoroutineContext().ensureActive()
        on.turn.toolStarted()
        val raw = runTool(effective, on, voice, posted)
        return cut(effective.tool, applyAfter(session, effective, raw))
    }

    /** A result the model reads is never larger than its tool's `max_result_bytes` (decision 14). */
    private fun cut(tool: AgentTool, end: Settled): Settled = when (end) {
        is Settled.Text -> end.copy(text = bounds.cut(tool, end.text))
        is Settled.Error -> end.copy(text = bounds.cut(tool, end.text))
        is Settled.Refused, is Settled.Failed, is Settled.Stopped -> end
    }

    private suspend fun applyBefore(
        session: splice.harness.agent.AgentSession?,
        asked: ModelCall,
    ): HookRuns.ToolBefore = hooks?.let { h ->
        session?.let { h.phaseTwo.beforeToolCall(it, asked.tool.name, asked.input) }
    } ?: HookRuns.ToolBefore.Go(asked.input)

    private suspend fun runTool(
        asked: ModelCall,
        on: CallFor,
        voice: HeldVoice,
        posted: WorkerPosted,
    ): Settled = when (val tool = asked.tool) {
        is AgentTool.OfPort -> ported(tool, asked.input, posted)
        is AgentTool.OfCapability -> worked(tool.capability, asked, on, voice, posted)
    }

    private suspend fun applyAfter(
        session: splice.harness.agent.AgentSession?,
        asked: ModelCall,
        raw: Settled,
    ): Settled {
        val h = hooks ?: return raw
        val s = session ?: return raw
        val pair = settledText(raw)
        return if (pair == null) {
            raw
        } else {
            val after = h.phaseTwo.afterToolCall(s, asked.tool.name, asked.input, pair.first, pair.second)
            when (after) {
                is HookRuns.ToolAfter.Refused -> Settled.Refused(after.reason)
                is HookRuns.ToolAfter.Go -> if (after.replaced) Settled.Text(after.text) else raw
            }
        }
    }

    private fun settledText(raw: Settled): Pair<String, Boolean>? = when (raw) {
        is Settled.Text -> raw.text to false
        is Settled.Error -> raw.text to true
        is Settled.Refused, is Settled.Failed, is Settled.Stopped -> null
    }

    /** A port's tool answers within its time limit, or the model is told it did not (decision 14). */
    private suspend fun ported(tool: AgentTool.OfPort, input: JsonElement, posted: WorkerPosted): Settled {
        val answer = bounds.answer(tool, input, posted)
        return if (answer.error) Settled.Error(answer.text) else Settled.Text(answer.text)
    }

    /** What [asked] come to when the request's rounds have reached [cap], its `max_rounds`: none is worked, and each
     *  one's result tells the model so, which then answers with what it has (decision 14). */
    fun notRun(asked: List<ModelCall>, cap: Int): Answered {
        log("[$head] a turn reached its limit of $cap rounds of tool calls; the model is told and answers\n")
        return results.of(asked, asked.map { Settled.Error(unrun(it, cap)) })
    }

    /** What the person reads when a turn ends between two of its rounds because [why]: what its rounds billed so far
     *  used up a budget or a cap it is held to, so its model's last calls are not run (decision 15). */
    fun spentOut(why: String): String {
        log("[$head] a turn ended between its rounds, its last tool calls not run: ${LogSafe.str(why)}\n")
        return "[splice: this turn ended here and the model's last tool calls were not run: $why.]"
    }

    private fun unrun(call: ModelCall, cap: Int): String =
        "${call.tool.label} was not run: this turn reached its limit of $cap rounds of tool calls (max_rounds). " +
            "Call no more tools in this turn. Answer now with what you have, and say what is left to do."

    private suspend fun worked(
        capability: Capability,
        asked: ModelCall,
        on: CallFor,
        voice: HeldVoice,
        posted: WorkerPosted,
    ): Settled = when (val end = calls.work(capability, on.copy(input = asked.input), posted, voice)) {
        is WorkerEnd.Result -> Settled.Text(end.text)
        is WorkerEnd.Refusal -> if (capability.result.mayRefuse) {
            Settled.Refused(end.reason)
        } else {
            Settled.Failed("it refused the turn, which it may not")
        }
        is WorkerEnd.Failed -> Settled.Failed(end.why)
    }

    /** The results of [asked], each one's from [settled] at the same place, or the first refusal among them. */
    fun answered(asked: List<ModelCall>, settled: List<Settled>): Answered = results.of(asked, settled)
}

/** why: a port's tool names no colour of its own; a held turn on one says its label in the capabilities' default. */
private const val PORT_COLOR = "cyan"
