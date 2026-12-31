package splice.provider.antigravity.door

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.selects.onTimeout
import kotlinx.coroutines.selects.select
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import splice.core.util.JsonWire
import splice.provider.antigravity.AcpDispatch
import splice.provider.antigravity.AcpIncoming
import splice.provider.antigravity.AgySession
import kotlin.time.Duration.Companion.seconds
import kotlin.time.TimeSource

internal data class PromptTools(val pages: DoorLongMessage, val journal: DoorToolJournal, val throttle: DoorThrottle)

/** Drives one active ACP prompt until it finishes or pauses on bridged MCP tool calls. */
internal class PromptDriver(
    private val agy: AgySession,
    prompt: ActivePrompt,
    private val bridge: DoorToolBridge,
    private val sink: DoorAgySink,
    private val tools: PromptTools,
    private val steer: CompletableDeferred<List<String>>,
    private val state: DoorAgySessionState,
    private val input: DoorInput? = null,
) {
    var interruptedAt: List<String>? = null
        private set
    var cancelled = false
        private set

    private val mailbox: PromptMailbox get() = active.mailbox
    var active = prompt
        private set
    private var continuations = 0
    private val inputTokens: Long get() = active.usage.context
    private val said = StringBuilder()
    private var pendingBanner = false
    private var internalWork = false
    private var requestedAnswer = false
    private var responseStart = 0
    private var firstOutputDue = if (sink.live) TimeSource.Monotonic.markNow() + FIRST_OUTPUT_WAIT else null

    /** What agy has said to the person in this HTTP turn. */
    val answer: String get() = said.toString()
    private val acp = AcpDispatch()
    private val permission = DoorToolPermission(state.snapshot().mcpApplied)

    suspend fun drive(): DoorAgyTurnResult {
        try {
            tools.journal.uncertainty()?.let { notice ->
                said.append(notice)
                sink.onText(notice)
            }
            return stepLoop()
        } catch (cancelled: CancellationException) {
            cancelOnDisconnect()
            throw cancelled
        }
    }

    private suspend fun stepLoop(): DoorAgyTurnResult {
        var result: DoorAgyTurnResult? = null
        while (result == null) {
            result = if (state.isClosed()) {
                DoorAgyTurnResult.Failed(SESSION_CLOSED_MSG)
            } else {
                nextStep()?.let { advanceStep(it) }
            }
        }
        return result
    }

    private suspend fun advanceStep(step: LoopStep): DoorAgyTurnResult? = when (step) {
        is LoopStep.Interrupt -> {
            interruptedAt = step.prefix
            cancelOnDisconnect()
            sink.onText("\n[Splice] Stopped for the new message.\n")
            DoorAgyTurnResult.Completed(false, false, inputTokens, OUTPUT_UNREPORTED, interrupted = true)
        }
        LoopStep.SendNow -> interruptPrompt()
        LoopStep.Retry -> if (continueTurn(GO_ON)) null else DoorAgyTurnResult.Failed(PROMPT_REJECTED_MSG)
        is LoopStep.ToolCall -> if (forward(step.call)) pauseForTools() else null
        is LoopStep.AcpMessage -> handleAcpMessage(step.message)
        LoopStep.BridgeClosed -> DoorAgyTurnResult.Failed(SESSION_CLOSED_MSG)
        LoopStep.AcpClosed -> DoorAgyTurnResult.Failed("agy closed before finishing the turn")
    }

    /** Only Desktop-owned calls pause HTTP. Local results complete the same authenticated MCP exchange. */
    private suspend fun forward(call: BridgedToolCall): Boolean {
        if (!bridge.isCallPending(mailbox, call.id)) return false
        flushBanner()
        if (!tools.pages.unread()) input?.settle(DoorInputResult.ENTERED)
        val page = tools.pages.answer(call)
        if (page != null || tools.pages.unread()) {
            val reply = page ?: DoorToolAnswer("Read the remaining message pages first.", true)
            val result = BridgedToolResult(call.id, listOf(DoorToolRpc.text(reply.text)), reply.error)
            bridge.supplyResults(mailbox, listOf(result))
            return false
        }
        val recovered = tools.journal.begin(call)
        if (recovered != null) {
            bridge.supplyResults(mailbox, listOf(recovered))
            return false
        }
        val handler = sink.localTools[call.name]
        if (handler == null) {
            val offered = bridge.offerToDesktop(mailbox, call.id)
            if (offered) sink.onToolUse(call.id, call.name, JsonWire.string(call.input))
            return offered
        }
        localAnswer(handler, call)?.let { deliverLocal(call, it) }
        return false
    }

    private suspend fun deliverLocal(call: BridgedToolCall, answer: DoorToolAnswer) {
        val result = BridgedToolResult(call.id, listOf(DoorToolRpc.text(answer.text)), answer.error)
        tools.journal.finish(listOf(result))
        bridge.supplyResults(mailbox, listOf(result))
    }

    /** An interrupted local call retains its pending receipt. Only a recorded outcome permits reuse. */
    private suspend fun localAnswer(handler: DoorToolHandler, call: BridgedToolCall): DoorToolAnswer? =
        coroutineScope {
            val work = async { handler.answer(call.input) }
            select {
                work.onAwait { it }
                input?.interrupt()?.onAwait {
                    work.cancel()
                    null
                }
                steer.onAwait {
                    work.cancel()
                    null
                }
            }
        }

    private suspend fun pauseForTools(): DoorAgyTurnResult {
        var next = receiveNextToolCall()
        while (next != null) {
            forward(next)
            next = receiveNextToolCall()
        }
        return if (state.isClosed()) {
            DoorAgyTurnResult.Failed(SESSION_CLOSED_MSG)
        } else {
            DoorAgyTurnResult.Completed(
                hasToolUse = true,
                incomplete = false,
                inputTokens = inputTokens,
                outputTokens = OUTPUT_UNREPORTED,
            )
        }
    }

    private suspend fun receiveNextToolCall(): BridgedToolCall? =
        withTimeoutOrNull(PARALLEL_TOOL_BATCH_MS) {
            mailbox.calls.receiveCatching().getOrNull()
        }

    private suspend fun cancelOnDisconnect() {
        withContext(NonCancellable) {
            bridge.endPrompt(mailbox, "request cancelled")
            // During a rate-limit wait the prompt already has its terminal frame.
            if (tools.throttle.waiting) {
                cancelled = true
                return@withContext
            }
            agy.cancel()
            cancelled = withTimeoutOrNull(CANCEL_ACK_MS) { cancellationAcknowledged() } == true
        }
    }

    /** Only this coroutine reads ACP. Drain the old prompt before starting another one on its
     * session. A natural end crossing the cancel is already drained. No turn or process restart. */
    private suspend fun interruptPrompt(): DoorAgyTurnResult? {
        val port = input ?: return null
        if (!tools.throttle.waiting) {
            bridge.endPrompt(mailbox, "superseded by the user")
            agy.cancel()
            val ended = withTimeoutOrNull(CANCEL_ACK_MS) { cancellationAcknowledged(crossing = true) }
            if (ended != true) {
                return DoorAgyTurnResult.Failed("Gemini did not confirm the interruption. The correction was not sent.")
            }
        }
        port.settle(DoorInputResult.UNKNOWN)
        return replacePrompt(port, port.claim() ?: return null)
    }

    private suspend fun replacePrompt(port: DoorInput, text: String): DoorAgyTurnResult? {
        val fresh = bridge.openPrompt()
        if (fresh == null) {
            port.settle(DoorInputResult.MISSED)
            return DoorAgyTurnResult.Failed(SESSION_CLOSED_MSG)
        }
        tools.throttle.recovered()
        tools.throttle.begin()
        val id = agy.prompt(tools.pages.followUp(text))
        if (id == null) {
            // A failed flush may still have delivered a complete line.
            port.settle(DoorInputResult.UNKNOWN)
            state.endPrompt(fresh, PROMPT_REJECTED_MSG, markDead = true)
            return DoorAgyTurnResult.Failed(PROMPT_REJECTED_MSG)
        }
        active = ActivePrompt(id, fresh)
        if (!state.publishPrompt(active)) return DoorAgyTurnResult.Failed(SESSION_CLOSED_MSG)
        firstOutputDue = if (sink.live) TimeSource.Monotonic.markNow() + FIRST_OUTPUT_WAIT else null
        internalWork = false
        pendingBanner = false
        requestedAnswer = false
        continuations = 0
        if (said.isNotEmpty()) {
            said.append("\n\n")
            sink.onText("\n\n")
        }
        responseStart = said.length
        return null
    }

    /** Consume the old prompt's terminal record before the next prompt can see any of its output. */
    private suspend fun cancellationAcknowledged(crossing: Boolean = false): Boolean {
        for (message in agy.incoming) {
            when (val incoming = acp.classify(message)) {
                is AcpIncoming.Answer -> if (incoming.id == active.id) {
                    val result = acp.result(incoming.message)
                    if (result.failure != null) return false
                    if (result.stopReason == "cancelled") return true
                    if (!crossing) return false
                    val terminal = DoorPromptReply.read(incoming.message, inputTokens, OUTPUT_UNREPORTED)
                    if (terminal !is DoorAgyTurnResult.Completed) return false
                    if (!tools.pages.unread()) input?.settle(DoorInputResult.ENTERED)
                    return true
                }
                is AcpIncoming.Permission -> agy.answer(incoming.id, null)
                is AcpIncoming.Refused -> agy.refuse(incoming.id, incoming.method)
                is AcpIncoming.Update, AcpIncoming.Ignore -> Unit
            }
        }
        return false
    }

    @OptIn(ExperimentalCoroutinesApi::class)
    private suspend fun nextStep(): LoopStep? = select {
        steer.onAwait { LoopStep.Interrupt(it) }
        input?.interrupt()?.onAwait { LoopStep.SendNow }
        tools.throttle.remaining?.let { onTimeout(it) { LoopStep.Retry } }
        mailbox.calls.onReceiveCatching { res ->
            val call = res.getOrNull()
            if (call == null) LoopStep.BridgeClosed else LoopStep.ToolCall(call)
        }
        agy.incoming.onReceiveCatching { res ->
            val msg = res.getOrNull()
            if (msg == null) LoopStep.AcpClosed else LoopStep.AcpMessage(msg)
        }
        firstOutputDue?.let { due ->
            onTimeout(-due.elapsedNow()) {
                firstOutputDue = null
                sink.onNotice("[Splice] Still waiting for Gemini in this chat. You can steer or stop.")
                null
            }
        }
        tools.throttle.probeAfter?.let {
            onTimeout(it) {
                if (tools.throttle.reportRetry(sink)) firstOutputDue = null
                null
            }
        }
    }

    private suspend fun handleAcpMessage(msg: JsonObject): DoorAgyTurnResult? {
        val incoming = acp.classify(msg)
        if (incoming is AcpIncoming.Answer) return promptReply(incoming)
        handleSideEffect(incoming)
        return null
    }

    /** The turn's result; null while it goes on. */
    private suspend fun promptReply(incoming: AcpIncoming.Answer): DoorAgyTurnResult? {
        if (incoming.id != active.id || tools.throttle.waiting) return null
        val result = DoorPromptReply.read(incoming.message, inputTokens, OUTPUT_UNREPORTED)
        if (result is DoorAgyTurnResult.Completed && !tools.pages.unread()) {
            input?.settle(DoorInputResult.ENTERED)
        }
        val signedOut = result is DoorAgyTurnResult.Failed && result.signedOut
        // MCP work and previous attempts can leave a 429 in the same log. Only a failed reply
        // or agy's exact terminal banner can corroborate it. Never resend a successful generation.
        val failed = result is DoorAgyTurnResult.Failed || pendingBanner
        if (failed && !signedOut && tools.throttle.limited(incoming.message)) {
            firstOutputDue = null
            pendingBanner = false
            // A collected reply cannot say it is waiting, so only a live one waits.
            val wait = if (sink.live) tools.throttle.pause() else null
            if (wait == null) return DoorAgyTurnResult.Failed(STILL_LIMITED_MSG, limited = true)
            sink.onNotice("[Splice] Gemini is limiting requests. Continuing in $wait. You can still steer or stop.")
            return null
        }
        flushBanner()
        if (signedOut) return result
        tools.throttle.recovered()
        // Withdrawal and the sole reader compete for one claim. If withdrawal won, finish
        // this terminal frame here instead of waiting for a second answer to the old prompt.
        if (input != null && result is DoorAgyTurnResult.Completed && !tools.pages.unread()) {
            input.claim()?.let { return replacePrompt(input, it) }
        }
        return resumeOrFinish(result)
    }

    private fun resumeOrFinish(result: DoorAgyTurnResult): DoorAgyTurnResult? {
        if (result is DoorAgyTurnResult.Completed && tools.pages.unread()) {
            if (tools.pages.direct) return continueParts()
            if (goOn("Read the remaining message pages before answering.")) return null
            return DoorAgyTurnResult.Failed("Gemini did not finish reading the message")
        }
        if (result is DoorAgyTurnResult.Completed && !result.incomplete && internalWork &&
            said.substring(responseStart).isBlank()
        ) {
            // agy can send end_turn after a native tool or a thought, without sending an answer.
            // Ask for text once, on this very session. Never issue the command again.
            if (!requestedAnswer && goOn(ANSWER_ONLY)) {
                requestedAnswer = true
                return null
            }
            return DoorAgyTurnResult.Failed("Gemini finished internal work without returning an answer")
        }
        return if (DoorPromptReply.isBroken(result) && goOn()) null else result
    }

    /** max_tokens on an intermediate acknowledgment still means agy accepted that part. Only the
     * final answer can be truncated to the caller. Send every remaining part, including its images. */
    private fun continueParts(): DoorAgyTurnResult? {
        tools.throttle.begin()
        val next = agy.prompt(tools.pages.nextPart()) ?: return DoorAgyTurnResult.Failed(PROMPT_REJECTED_MSG)
        active = ActivePrompt(next, mailbox)
        if (state.publishPrompt(active)) return null
        return DoorAgyTurnResult.Failed(SESSION_CLOSED_MSG)
    }

    /** Asks agy to go on with the turn it gave up, in the session that holds the question and every tool result. */
    private fun goOn(instruction: String = GO_ON): Boolean {
        if (continuations == MAX_CONTINUATIONS) return false
        continuations += 1
        return continueTurn(instruction)
    }

    private fun continueTurn(instruction: String): Boolean {
        tools.throttle.begin()
        val next = agy.prompt(JsonPrimitive(instruction)) ?: return false
        active = ActivePrompt(next, mailbox)
        return state.publishPrompt(active)
    }

    private suspend fun handleSideEffect(incoming: AcpIncoming) {
        when (incoming) {
            is AcpIncoming.Update -> handleSessionUpdate(incoming.update)
            is AcpIncoming.Permission -> answerPermission(incoming.id, incoming.params)
            is AcpIncoming.Refused -> agy.refuse(incoming.id, incoming.method)
            is AcpIncoming.Answer, AcpIncoming.Ignore -> Unit
        }
    }

    // agy emits its own 429 banner as assistant text just before the failing terminal frame.
    // Hold only that exact chunk. A literal quotation followed by normal output must survive.
    private suspend fun flushBanner() {
        if (!pendingBanner) return
        pendingBanner = false
        said.append(LIMIT_BANNER)
        sink.onText(LIMIT_BANNER)
    }

    private suspend fun acceptText(text: String) {
        if (tools.pages.unread() || text.isEmpty()) return
        flushBanner()
        if (text == LIMIT_BANNER) {
            pendingBanner = true
        } else {
            firstOutputDue = null
            input?.settle(DoorInputResult.ENTERED)
            said.append(text)
            sink.onText(text)
        }
    }

    private suspend fun handleSessionUpdate(update: JsonObject) {
        acp.heard(agy, update)
        when (acp.sessionUpdate(update)) {
            "tool_call", "tool_call_update" -> internalWork = true
            "agent_thought_chunk" -> acp.contentText(update).takeIf(String::isNotEmpty)?.let {
                firstOutputDue = null
                internalWork = true
                if (!tools.pages.unread()) input?.settle(DoorInputResult.ENTERED)
                sink.onThinking(it)
            }
            "agent_message_chunk" -> acceptText(acp.contentText(update))
            "usage_update" -> active.usage.observe(update, acp.usageUsed(update))
        }
    }

    /** Allows only registered tools from our virtual Desktop Chat MCP server, one call at a time; declines everything
     *  else (including native tools, colliding names/suffixes, and requests lacking a one-time allow option). */
    private fun answerPermission(reqId: JsonElement, params: JsonObject) {
        agy.answer(reqId, permission.decide(params, bridge.registeredToolNames()))
    }

    private sealed class LoopStep {
        data class Interrupt(val prefix: List<String>) : LoopStep()
        data class ToolCall(val call: BridgedToolCall) : LoopStep()
        data class AcpMessage(val message: JsonObject) : LoopStep()
        data object SendNow : LoopStep()
        data object BridgeClosed : LoopStep()
        data object Retry : LoopStep()
        data object AcpClosed : LoopStep()
    }
}

// why: one status during a slow first generation, without replaying the input or setting a generation deadline.
private val FIRST_OUTPUT_WAIT = 15.seconds
private const val LIMIT_BANNER = "\n⚠ RESOURCE_EXHAUSTED (code 429): Resource has been exhausted (e.g. check quota).\n"

/** Default when a peer supplies neither generation counts nor terminal output. */
private const val OUTPUT_UNREPORTED = 0L

// why: short coalescing window to collect parallel MCP tool calls emitted together by agy into one tool_use turn.
private const val PARALLEL_TOOL_BATCH_MS = 40L

// why: bound generation repair separately from rate limits, which DoorThrottle bounds. agy already retries each
// prompt internally.
private const val MAX_CONTINUATIONS = 3
private const val ANSWER_ONLY = "The last step ended without a visible answer. Reply in text now using only what " +
    "you already have. Do not run tools or repeat actions. Explain any unfinished work."
private const val GO_ON = "Continue the interrupted turn from the last completed step. Use the existing conversation " +
    "and tool results. Do not repeat completed actions."
internal const val PROMPT_REJECTED_MSG = "agy ended before accepting prompt"
private const val STILL_LIMITED_MSG = "Gemini is still limiting requests"

// why: give a cancelled ACP prompt two seconds to yield its terminal record before retiring an unresponsive owner.
private const val CANCEL_ACK_MS = 2_000L
