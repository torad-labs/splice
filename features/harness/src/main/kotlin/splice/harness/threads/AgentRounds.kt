// NEW: the agent's call (docs/specs/harness.md, decision 12, Answered and Beside the client's calls). Every round of a
// turn whose request carries a capability's tool passes through here. The client is never shown a call of that tool.
// A message that calls it and nothing else is answered while the turn is held: the provider is sent the same request
// with the model's message and the worker's text as the call's result, and its answer goes on as the rest of the same
// response, as many times as the answer calls it again. The response ends once, with the last answer's ending, and its
// usage is the last request's input and cache counts with every round's output. What the provider produced is kept
// before the response ends. A message that calls it beside the client's tools ends as the client's calls, and the
// worker runs while the client runs them. Nothing caps the rounds unless a tool sets `max_rounds` (decision 14): then
// the calls past the cap are not worked, the model is told so in their results, and its next message ends the turn.
package splice.harness.threads

import kotlinx.serialization.json.JsonObject
import splice.core.failure.FailureCause
import splice.core.parse.lenientJson
import splice.core.turn.TurnOutcome
import splice.core.turn.Usage
import splice.core.turn.UsageField
import splice.core.turn.noRequestUsage
import splice.core.util.JsonScalars
import splice.harness.agent.AgentAsk
import splice.harness.agent.AgentTool
import splice.harness.agent.AgentWire
import splice.harness.agent.Answered
import splice.harness.agent.ModelCall
import splice.harness.agent.USER
import splice.harness.capabilities.CallFor
import splice.upstream.InterceptedRoundPost
import splice.upstream.RedirectableRoundPost
import splice.upstream.RoundBody
import splice.upstream.RoundBodyInterceptor
import splice.upstream.RoundBodyPost
import splice.upstream.RoundInterceptor
import splice.upstream.RoundResult
import splice.upstream.sse.WireSink
import splice.upstream.transport.TurnDeclined

/** The rounds of one request of [session], whose tools splice answers are [tools] by name, sent as [offered]. */
internal class AgentRounds(
    private val session: String,
    private val tools: Map<String, AgentTool>,
    private val offered: List<JsonObject>,
    private val on: CallFor,
    private val answers: AgentAnswers,
    private val besides: AgentBeside,
    /** Where the request after an answered call comes from. */
    private val next: AgentAsk,
) : RoundInterceptor, RoundBodyInterceptor {
    private val wire = AgentWire()
    private val marks = CacheMarks()

    /** The rounds of one request splice answers calls in, when a tool it answers sets `max_rounds`: the smallest
     *  set. Null, as it is unless someone sets one, is no cap. */
    private val cap: Int? = tools.values.mapNotNull { it.limits.maxRounds }.minOrNull()

    /** The rounds splice has answered calls in, over the whole request: a mode's `on_stop` hook that continues the
     *  turn passes the request through here again, and the cap is the request's, not each pass's. */
    private var worked = 0

    override suspend fun intercept(bodyJson: String, sink: WireSink, postRound: InterceptedRoundPost): RoundResult =
        intercept(RoundBody.Text(bodyJson), sink, postRound)

    override suspend fun intercept(body: RoundBody, sink: WireSink, postRound: InterceptedRoundPost): RoundResult {
        val turn = SoFar()
        var round = body
        while (true) {
            when (val step = round(turn, round, sink, postRound)) {
                is Step.Ended -> return step.result
                is Step.Again -> round = step.body
            }
        }
    }

    /** One round of the turn: it ends the turn, or its calls are answered and the provider is asked again. */
    private suspend fun round(turn: SoFar, body: RoundBody, sink: WireSink, postRound: InterceptedRoundPost): Step {
        val seen = AgentSink(sink, tools.keys)
        val posted = post(postRound, body, AgentTyped(seen, seen.message))
        val outcome = (posted as? RoundResult.Outcome)?.outcome as? TurnOutcome.Success
            ?: return Step.Ended(failed(turn, posted))
        val made = Made(seen.message.blocks(), seen.message.shown(), outcome, posted)
        turn.took(made.shown, outcome.usage)
        val asked = asked(made.message)
        return when {
            asked.isEmpty() || outcome.incomplete -> Step.Ended(ended(turn, made))
            made.message.any(::clients) -> Step.Ended(beside(turn, made, asked))
            turn.capped -> Step.Ended(ended(turn, unrun(turn, made, sink)))
            else -> answered(turn, body, made.message, worked(turn, asked)) ?: Step.Ended(ended(turn, made))
        }
    }

    /** The results of [asked]: each call worked, or, when the request's rounds have reached the cap, none of them, and
     *  the model told so. */
    private suspend fun worked(turn: SoFar, asked: List<ModelCall>): Answered {
        val limit = cap
        if (limit == null || worked < limit) {
            worked++
            return answers.answer(asked, on)
        }
        turn.capped = true
        return answers.notRun(asked, limit)
    }

    /** The model was told the cap was reached and called again. Its calls are left out, the person is told why the
     *  turn ends here, and the turn ends as an answer: no call of the client's is in it. */
    private suspend fun unrun(turn: SoFar, made: Made, sink: WireSink): Made {
        val note = "[splice: this turn reached its limit of $cap rounds of tool calls (max_rounds), and the model's " +
            "last calls were not run. Ask it to continue, or raise max_rounds.]"
        sink.addTextBlock(note)
        val block = wire.text(note)
        turn.client += block
        val text = made.outcome.text.copy(bodyText = made.outcome.text.bodyText + note, emittedText = true)
        val shown = made.shown.dropLastWhile(wire::isThinking) + block
        return made.copy(shown = shown, outcome = made.outcome.copy(hasToolUse = false, text = text))
    }

    /** A round that did not succeed ends the turn as it ended; after an answered call it is not carried on. */
    private fun failed(turn: SoFar, posted: RoundResult): RoundResult =
        if (turn.answered) unresumable(turn, posted) else posted

    /** Whether [block] is a call of one of the client's own tools. */
    private fun clients(block: JsonObject): Boolean = wire.isCall(block) && wire.callName(block) !in tools

    /** The calls' results go to the provider with the model's message, as the same request again; a refusal ends it.
     *  Null when the next request cannot be made, and the round ends the turn. */
    private fun answered(turn: SoFar, body: RoundBody, message: List<JsonObject>, answered: Answered): Step? =
        when (answered) {
            is Answered.Refused ->
                Step.Ended(RoundResult.Ended(TurnDeclined(FailureCause.Splice.Declined(answered.why))))
            is Answered.Results -> {
                val made = listOf(
                    wire.message(wire.assistant, message),
                    wire.message(USER, answered.blocks),
                )
                next.next(request(body), turn.produced + made, made)?.let { request ->
                    turn.produced += made
                    Step.Again(RoundBody.Tree(request))
                }
            }
        }

    /** The round's request as a tree, to send again with the call's result. */
    private fun request(body: RoundBody): JsonObject? =
        (body as? RoundBody.Tree)?.element as? JsonObject ?: JsonScalars.objectOrNull(lenientJson, body.text)

    /** The turn's round into [sink]: a post that cannot be pointed at a sink of its own goes to the client as it is. */
    private suspend fun post(post: InterceptedRoundPost, body: RoundBody, sink: WireSink): RoundResult = when (post) {
        is RoundBodyPost -> post.postInto(body, sink)
        is RedirectableRoundPost -> post.into(body.text, sink)
        else -> post(body.text)
    }

    /** The calls of [message] of the capabilities' tools, in the order the model made them. */
    private fun asked(message: List<JsonObject>): List<ModelCall> = message.filter(wire::isCall).mapNotNull { block ->
        val name = wire.callName(block) ?: return@mapNotNull null
        val tool = tools[name]?.takeIf { on.turn.toolPolicy?.isToolAllowed(name) != false } ?: return@mapNotNull null
        val id = wire.callId(block) ?: return@mapNotNull null
        ModelCall(id, tool, block[INPUT] ?: JsonObject(emptyMap()))
    }

    /** The last round ended the turn. When a call was answered on the way, what the provider produced is kept first, in
     *  a shape it takes back: a call of a capability the last message made gets no result (the answer reached its token
     *  limit, or the next request could not be made), so it is left out, with any thinking that would then end the
     *  message. */
    private fun ended(turn: SoFar, made: Made): RoundResult {
        if (!turn.answered) return made.posted
        val last = made.shown.dropLastWhile(wire::isThinking).ifEmpty { null }
        val produced = turn.produced + listOfNotNull(last?.let { wire.message(wire.assistant, it) })
        besides.put(session, KeptCall(marks.key(turn.client), produced, offered))
        return RoundResult.Outcome(made.outcome.copy(usage = turn.usage(made.outcome.usage)))
    }

    /** The message calls the capability beside the client's tools: the client gets its calls, and the worker starts. */
    private suspend fun beside(turn: SoFar, made: Made, asked: List<ModelCall>): RoundResult {
        val call = KeptCall(
            marks.key(turn.client),
            turn.produced + wire.message(wire.assistant, made.message),
            offered,
            beside = asked.map { KeptResult(it.id, it.tool.name) },
        )
        besides.start(session, call, asked, on)
        return RoundResult.Outcome(made.outcome.copy(usage = turn.usage(made.outcome.usage)))
    }

    /** What one round came to: the model's whole message, the blocks of it the client was [shown], its successful
     *  outcome, and the result as posted. */
    private data class Made(
        val message: List<JsonObject>,
        val shown: List<JsonObject>,
        val outcome: TurnOutcome.Success,
        val posted: RoundResult,
    )

    /** Where a round leaves the turn: ended with [Ended.result], or asked again with [Again.body]. */
    private sealed class Step {
        class Ended(val result: RoundResult) : Step()

        class Again(val body: RoundBody) : Step()
    }

    /** A round after an answered call failed: it is not carried on from its partial output, which a continuation would
     *  put after the turn's first request and not after the call. Its usage still counts, and so does the output of
     *  the rounds before it. */
    private fun unresumable(turn: SoFar, posted: RoundResult): RoundResult {
        val failure = (posted as? RoundResult.Outcome)?.outcome as? TurnOutcome.Failure ?: return posted
        val last = failure.salvagedUsage + (failure.partial?.usage ?: noRequestUsage)
        return RoundResult.Outcome(failure.copy(partial = null, salvagedUsage = turn.written() + last))
    }

    /** The turn so far: the blocks the client was shown, the messages the provider produced before the last, and the
     *  output of every round. */
    private class SoFar {
        val client = mutableListOf<JsonObject>()
        val produced = mutableListOf<JsonObject>()
        private var output = 0L

        /** The cap on the request's rounds was reached and the model told so: its next message ends the turn. */
        var capped = false

        val answered: Boolean get() = produced.isNotEmpty()

        fun took(shown: List<JsonObject>, usage: Usage) {
            client += shown
            output += usage.outputTokens
        }

        /** The output of the rounds so far, as usage of no request of its own. */
        fun written(): Usage = noRequestUsage.copy(outputTokens = output, reported = setOf(UsageField.OUTPUT))

        /** The last request's input and cache counts, with the output of every round. */
        fun usage(last: Usage): Usage = last.copy(outputTokens = output)
    }
}

private const val INPUT = "input"
