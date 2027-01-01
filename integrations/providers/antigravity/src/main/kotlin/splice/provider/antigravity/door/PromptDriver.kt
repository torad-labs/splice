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

internal class PromptTools(
    val pages: DoorLongMessage,
    val journal: DoorToolJournal,
    val throttle: DoorThrottle,
    private val summarizing: Boolean = false,
) {
    suspend fun interruption(sink: DoorAgySink, inputTokens: Long): DoorAgyTurnResult {
        // Success would let Desktop replace its history with a partial summary.
        if (summarizing) {
            return DoorAgyTurnResult.Failed("A new message interrupted the summary.", summarySuperseded = true)
        }
        sink.onText("\n[Splice] Stopped for the new message.\n")
        return DoorAgyTurnResult.Completed(false, false, inputTokens, OUTPUT_UNREPORTED, interrupted = true)
    }

    suspend fun receiveNextToolCall(mailbox: PromptMailbox): BridgedToolCall? =
        withTimeoutOrNull(PARALLEL_TOOL_BATCH_MS) {
            mailbox.calls.receiveCatching().getOrNull()
        }

    fun unconfirmed(): DoorAgyTurnResult.Failed = DoorAgyTurnResult.Failed(
        "Delivery is uncertain because Gemini did not confirm all input. Splice kept the request for recovery.",
        invalidRequest = true,
    )

    fun usesContext(incoming: AcpIncoming, prompt: Long, acp: AcpDispatch): Boolean = when (incoming) {
        is AcpIncoming.Answer -> incoming.id == prompt
        is AcpIncoming.Update ->
            acp.sessionUpdate(incoming.update) in setOf("agent_message_chunk", "agent_thought_chunk")
        is AcpIncoming.Permission -> true
        is AcpIncoming.Refused, AcpIncoming.Ignore -> false
    }

    fun forDesktop(call: BridgedToolCall): BridgedToolCall = journal.report?.latest(call) ?: call

    fun entered(input: DoorInput?) {
        if (!pages.unread()) input?.settle(DoorInputResult.ENTERED)
    }

    fun drained(
        reply: JsonObject,
        crossing: Boolean,
        input: DoorInput?,
        usage: PromptUsage,
        banner: PromptBanner,
    ): Boolean {
        val result = AcpDispatch().result(reply)
        if (result.failure != null) return false
        usage.finishDrain(result.usage)
        if (result.stopReason == "cancelled") return true
        if (!crossing) return false
        val terminal = DoorPromptReply.read(reply, 0, OUTPUT_UNREPORTED)
        if (terminal !is DoorAgyTurnResult.Completed) return false
        if (banner.exhausted(terminal) == null) entered(input)
        return true
    }

    suspend fun pause(sink: DoorAgySink, attempts: PromptAttempts): DoorAgyTurnResult? {
        val wait = if (sink.live && attempts.canRecover) throttle.pause(attempts.retries) else null
        if (wait == null) return DoorAgyTurnResult.Failed(STILL_LIMITED_MSG, limited = true)
        sink.onNotice("[Splice] Gemini is limiting requests. Continuing in $wait. You can still steer or stop.")
        return null
    }
}

/** Drives one active ACP prompt until it finishes or pauses on bridged MCP tool calls. */
internal class PromptDriver(
    private val agy: AgySession,
    prompt: ActivePrompt,
    private val bridge: DoorToolBridge,
    private var sink: DoorAgySink,
    private val tools: PromptTools,
    private var steer: CompletableDeferred<List<String>>,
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
    private val inputTokens: Long get() = active.usage.context
    private val said = StringBuilder()
    private var banner = PromptBanner()
    private var internalWork = false
    private var requestedAnswer = false
    private var anyText = false
    private var currentText = false
    private var firstOutputDue = if (sink.live) TimeSource.Monotonic.markNow() + FIRST_OUTPUT_WAIT else null

    /** What agy has said to the person in this HTTP turn. */
    val answer: String get() = said.toString()
    private val acp = AcpDispatch()
    private val permission = DoorToolPermission(state.snapshot().mcpApplied)

    private val paused = PausedResponse()

    /** A held call has no HTTP sink yet. A completed correction needs no
     * second cancellation. Either can be superseded before Desktop returns. */
    suspend fun untilCallback(returning: CompletableDeferred<Unit>) {
        val port = input ?: return
        while (!state.isClosed() && !returning.isCompleted) {
            if (paused.held) {
                val forced = withTimeoutOrNull(CALLBACK_RETENTION) {
                    if (paused.failed) {
                        returning.await()
                        false
                    } else {
                        port.awaitForce(returning)
                    }
                }
                if (forced == null) state.markDead()
                if (forced != true) return
                paused.supersede()
            } else {
                nextStep(returning)?.let { paused.accept(it) }
            }
        }
    }

    private inner class PausedResponse {
        private var call: LoopStep.ToolCall? = null
        private var terminal: DoorAgyTurnResult? = null
            set(value) {
                field = value
                when (value) {
                    is DoorAgyTurnResult.Completed -> {
                        val pause = (sink as? DesktopToolPause)?.takeIf { value.finalAnswer }
                        if (pause != null && input != null) {
                            val calls = pause.original.mailbox.exposed
                            tools.journal.answered(input.session, calls, pause.output.answer())
                        }
                        state.pausedCorrection("completed")
                    }
                    is DoorAgyTurnResult.Failed -> {
                        input?.settle(DoorInputResult.UNKNOWN)
                        if (value.quotaReset == null) input?.close()
                        state.pausedCorrection("failed")
                    }
                    null -> Unit
                }
            }
        val failed get() = (terminal as? DoorAgyTurnResult.Failed)?.let { it.quotaReset == null } == true
        val held get() = call != null || terminal != null

        suspend fun accept(step: LoopStep) {
            if (step is LoopStep.ToolCall) {
                if (step.call.contextConfirmed) tools.entered(input)
                call = step
                state.pausedCorrection("awaiting tool")
            } else {
                terminal = advanceStep(step)
            }
        }

        suspend fun supersede() {
            call = null
            terminal = when (val ended = terminal) {
                is DoorAgyTurnResult.Completed -> resumeOrFinish(ended)
                is DoorAgyTurnResult.Failed -> {
                    // Only an explicit new force after a clean quota terminal can try again.
                    val port = checkNotNull(input)
                    val text = checkNotNull(port.claim())
                    replacePrompt(port, tools.pages.followUp(text))
                }
                null -> interruptPrompt()
            }
        }

        fun take(): LoopStep? {
            val pending = call ?: return null
            call = null
            return if (input?.interrupt()?.isCompleted == true) LoopStep.SendNow else pending
        }

        suspend fun result(): DoorAgyTurnResult? = when (val ended = terminal) {
            is DoorAgyTurnResult.Completed -> resumeOrFinish(ended)
            is DoorAgyTurnResult.Failed -> {
                if (ended.quotaReset != null && input?.interrupt()?.isCompleted == true) supersede()
                terminal
            }
            null -> null
        }
    }

    suspend fun drive(
        response: DoorAgySink? = null,
        interruption: CompletableDeferred<List<String>> = steer,
    ): DoorAgyTurnResult {
        try {
            if (response != null) {
                checkNotNull(sink as? DesktopToolPause).output.replay(response, said)
                sink = response
                steer = interruption
                // Desktop can finish a tool after this prompt started. Replay
                // the receipt when the replacement asks for that same effect.
                tools.journal.rewindForRecovery(active.effectStart)
            } else {
                tools.journal.uncertainty()?.let { notice ->
                    anyText = true
                    currentText = true
                    said.append(notice)
                    sink.onText(notice)
                }
            }
            val result = paused.result() ?: stepLoop()
            // EOF and a closed bridge can end the last attempt without an ACP reply.
            if (result is DoorAgyTurnResult.Failed && !active.attempts.canRecover) {
                return result.copy(recoverySpent = true)
            }
            return result
        } catch (cancelled: CancellationException) {
            cancelOnDisconnect()
            throw cancelled
        }
    }

    private suspend fun stepLoop(): DoorAgyTurnResult {
        var result: DoorAgyTurnResult? = null
        while (result == null) {
            if (state.isClosed()) return DoorAgyTurnResult.Failed(SESSION_CLOSED_MSG)
            val step = paused.take() ?: nextStep() ?: continue
            if (step is LoopStep.ToolCall && !step.call.contextConfirmed) return tools.unconfirmed()
            result = advanceStep(step)
        }
        return result
    }

    private suspend fun advanceStep(step: LoopStep): DoorAgyTurnResult? = when (step) {
        is LoopStep.Interrupt -> {
            interruptedAt = step.prefix
            cancelOnDisconnect()
            tools.interruption(sink, inputTokens)
        }
        LoopStep.SendNow -> interruptPrompt()
        LoopStep.Retry -> retryPrompt()
        is LoopStep.ToolCall -> if (forward(step.call)) pauseForTools() else null
        is LoopStep.AcpMessage -> handleAcpMessage(step.message)
        LoopStep.BridgeClosed -> DoorAgyTurnResult.Failed(SESSION_CLOSED_MSG)
        LoopStep.AcpClosed -> DoorAgyTurnResult.Failed("agy closed before finishing the turn")
    }

    /** Only Desktop-owned calls pause HTTP. Local results complete the same authenticated MCP exchange. */
    private suspend fun forward(received: BridgedToolCall): Boolean {
        if (!bridge.isCallPending(mailbox, received.id)) return false
        flushBanner()
        tools.entered(input)
        val page = tools.pages.answer(received)
        if (page != null || tools.pages.unread()) {
            val reply = page ?: DoorToolAnswer("Read the remaining message pages first.", true)
            val result = BridgedToolResult(received.id, listOf(DoorToolRpc.text(reply.text)), reply.error)
            bridge.supplyResults(mailbox, listOf(result))
            return false
        }
        val call = tools.forDesktop(received)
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
        var next = tools.receiveNextToolCall(mailbox)
        while (next != null) {
            if (!next.contextConfirmed) return tools.unconfirmed()
            forward(next)
            next = tools.receiveNextToolCall(mailbox)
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

    private suspend fun cancelOnDisconnect() {
        withContext(NonCancellable) {
            val complete = bridge.contextReady
            bridge.endPrompt(mailbox, "request cancelled")
            // During a rate-limit wait the prompt already has its terminal frame.
            if (tools.throttle.waiting) {
                cancelled = complete
                return@withContext
            }
            agy.cancel()
            cancelled = withTimeoutOrNull(CANCEL_ACK_MS) { cancellationAcknowledged() } == true && complete
        }
    }

    /** Only this coroutine reads ACP. Drain the old prompt before starting another one on its
     * session. A natural end crossing the cancel is already drained. No turn or process restart. */
    private suspend fun interruptPrompt(): DoorAgyTurnResult? {
        val port = input ?: return null
        if (!tools.throttle.waiting) {
            if (!bridge.interrupt(mailbox)) return null
            agy.cancel()
            val ended = withTimeoutOrNull(CANCEL_ACK_MS) { cancellationAcknowledged(crossing = true) }
            if (ended != true) {
                return DoorAgyTurnResult.Failed(
                    "Gemini did not confirm the interruption. The correction was not sent.",
                    invalidRequest = true,
                )
            }
        }
        port.settle(DoorInputResult.UNKNOWN)
        return replacePrompt(port, tools.pages.followUp(port.claim() ?: return null))
    }

    private suspend fun replacePrompt(port: DoorInput, content: JsonElement): DoorAgyTurnResult? {
        val fresh = bridge.openPrompt()
        if (fresh == null) {
            port.settle(DoorInputResult.MISSED)
            return DoorAgyTurnResult.Failed(SESSION_CLOSED_MSG)
        }
        tools.throttle.recovered()
        tools.throttle.begin()
        val id = agy.prompt(content)
        if (id == null) {
            // A failed flush may still have delivered a complete line.
            port.settle(DoorInputResult.UNKNOWN)
            state.endPrompt(fresh, PROMPT_REJECTED_MSG, markDead = true)
            return DoorAgyTurnResult.Failed(PROMPT_REJECTED_MSG)
        }
        state.report(active)
        active = ActivePrompt(id, fresh, PromptAttempts(correction = true), tools.journal.checkpoint())
        if (!state.publishPrompt(active)) return DoorAgyTurnResult.Failed(SESSION_CLOSED_MSG)
        firstOutputDue = if (sink.live) TimeSource.Monotonic.markNow() + FIRST_OUTPUT_WAIT else null
        internalWork = false
        banner = PromptBanner()
        requestedAnswer = false
        if (anyText) {
            if (sink !is DesktopToolPause) said.append("\n\n")
            sink.onText("\n\n")
        }
        currentText = false
        return null
    }

    /** Consume the old prompt's terminal record before the next prompt can see any of its output. */
    private suspend fun cancellationAcknowledged(crossing: Boolean = false): Boolean {
        for (message in agy.incoming) {
            when (val incoming = acp.classify(message, agy.id)) {
                is AcpIncoming.Answer -> if (incoming.id == active.id) {
                    return tools.drained(incoming.message, crossing, input, active.usage, banner)
                }
                is AcpIncoming.Permission -> agy.answer(incoming.id, null)
                is AcpIncoming.Refused -> agy.refuse(incoming.id, incoming.method)
                is AcpIncoming.Update -> banner.discard(acp, incoming.update, active.usage)
                AcpIncoming.Ignore -> Unit
            }
        }
        return false
    }

    @OptIn(ExperimentalCoroutinesApi::class)
    private suspend fun nextStep(returning: CompletableDeferred<Unit>? = null): LoopStep? = select {
        returning?.onAwait { null }
        steer.onAwait { LoopStep.Interrupt(it) }
        // Keep reading ACP while hooks run. A force stays latched on the port until the final ACK.
        val pending = bridge.pendingContext
        if (pending == null) {
            input?.interrupt()?.onAwait { LoopStep.SendNow }
        } else {
            pending.onAwait { null }
        }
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
        val incoming = acp.classify(msg, agy.id)
        if (!bridge.contextReady && tools.usesContext(incoming, active.id, acp)) return tools.unconfirmed()
        when (incoming) {
            is AcpIncoming.Update -> handleSessionUpdate(incoming.update)
            is AcpIncoming.Permission ->
                agy.answer(incoming.id, permission.decide(incoming.params, bridge.registeredToolNames()))
            is AcpIncoming.Refused -> agy.refuse(incoming.id, incoming.method)
            is AcpIncoming.Answer -> return promptReply(incoming)
            AcpIncoming.Ignore -> Unit
        }
        return null
    }

    /** The turn's result; null while it goes on. */
    private suspend fun promptReply(incoming: AcpIncoming.Answer): DoorAgyTurnResult? {
        if (incoming.id != active.id || tools.throttle.waiting) return null
        val result = DoorPromptReply.read(incoming.message, inputTokens, OUTPUT_UNREPORTED)
        if (result is DoorAgyTurnResult.Completed) {
            active.usage.finish(result)
            banner.exhausted(result)?.let { return it }
            tools.entered(input)
        }
        if ((result as? DoorAgyTurnResult.Failed)?.signedOut == true) {
            flushBanner()
            return result
        }
        // A log entry alone can belong to earlier MCP work.
        val failed = result is DoorAgyTurnResult.Failed || banner.transient
        if (failed && tools.throttle.limited(incoming.message)) {
            firstOutputDue = null
            banner = PromptBanner()
            return tools.pause(sink, active.attempts)
        }
        flushBanner()
        tools.throttle.recovered()
        return resumeOrFinish(result)
    }

    private suspend fun resumeOrFinish(result: DoorAgyTurnResult): DoorAgyTurnResult? {
        if (result !is DoorAgyTurnResult.Completed) {
            return if (DoorPromptReply.isBroken(result) && goOn()) null else result
        }
        if (tools.pages.unread()) return continueParts()
        // If withdrawal won the claim, finish this terminal frame instead of waiting for another.
        return if (input == null) afterInternalWork(result) else followUp(input, result)
    }

    private suspend fun followUp(port: DoorInput, result: DoorAgyTurnResult.Completed): DoorAgyTurnResult? {
        port.claim()?.let { return replacePrompt(port, tools.pages.followUp(it)) }
        if (sink is DesktopToolPause) return afterInternalWork(result)
        val extra = tools.journal.pendingContent() ?: return afterInternalWork(result)
        val failed = replacePrompt(port, tools.pages.followUp(extra))
        if (failed == null) tools.journal.markMessagesSupplied()
        return failed
    }

    private fun afterInternalWork(result: DoorAgyTurnResult.Completed): DoorAgyTurnResult? {
        if (result.incomplete || !internalWork) return result
        if (currentText) return result
        // A native tool or thought ended without text. Ask for an answer once, never rerun the command.
        if (!requestedAnswer && goOn(ANSWER_ONLY)) {
            requestedAnswer = true
            return null
        }
        return DoorAgyTurnResult.Failed("Gemini finished internal work without returning an answer")
    }

    private fun retryPrompt(): DoorAgyTurnResult? =
        if (submit(JsonPrimitive(GO_ON), PromptReason.RATE_LIMIT)) {
            null
        } else {
            DoorAgyTurnResult.Failed(PROMPT_REJECTED_MSG)
        }

    /** max_tokens on an intermediate acknowledgment still means agy accepted that part. Only the
     * final answer can be truncated to the caller. Send every remaining part, including its images. */
    private fun continueParts(): DoorAgyTurnResult? {
        if (!tools.pages.direct) {
            if (goOn("Read the remaining message pages before answering.")) return null
            return DoorAgyTurnResult.Failed("Gemini did not finish reading the message")
        }
        if (submit(tools.pages.nextPart(), PromptReason.PAGE)) return null
        return DoorAgyTurnResult.Failed(PROMPT_REJECTED_MSG)
    }

    private fun goOn(instruction: String = GO_ON): Boolean =
        submit(JsonPrimitive(instruction), PromptReason.CONTINUATION)

    private fun submit(content: JsonElement, reason: PromptReason): Boolean {
        val recovery = reason != PromptReason.PAGE
        if (recovery && !active.attempts.canRecover) return false
        tools.throttle.begin()
        val next = agy.prompt(content) ?: return false
        if (recovery) tools.journal.rewindForRecovery(active.effectStart)
        active.attempts.advance(active.usage.observed, reason)
        banner = PromptBanner()
        active = active.copy(id = next)
        return state.publishPrompt(active)
    }

    private suspend fun flushBanner(text: String = banner.drain()) {
        if (tools.pages.unread() || text.isEmpty()) return
        firstOutputDue = null
        input?.settle(DoorInputResult.ENTERED)
        anyText = true
        if (text.isNotBlank()) currentText = true
        if (sink !is DesktopToolPause) said.append(text)
        sink.onText(text)
    }

    private suspend fun handleSessionUpdate(update: JsonObject) {
        acp.heard(agy, update)
        when (acp.sessionUpdate(update)) {
            "tool_call", "tool_call_update" -> internalWork = true
            "agent_thought_chunk" -> acp.contentText(update).takeIf(String::isNotEmpty)?.let {
                firstOutputDue = null
                internalWork = true
                tools.entered(input)
                sink.onThinking(it)
            }
            "agent_message_chunk" -> flushBanner(banner.read(acp.contentText(update)))
            "usage_update" -> active.usage.observe(update, acp.usageUsed(update))
        }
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

/** Default when a peer supplies neither generation counts nor terminal output. */
private const val OUTPUT_UNREPORTED = 0L

// why: short coalescing window to collect parallel MCP tool calls emitted together by agy into one tool_use turn.
private const val PARALLEL_TOOL_BATCH_MS = 40L

private const val ANSWER_ONLY = "The last step ended without a visible answer. Reply in text now using only what " +
    "you already have. Do not run tools or repeat actions. Explain any unfinished work."
private const val GO_ON = "Continue the interrupted turn from the last completed step. Use the existing conversation " +
    "and tool results. Do not repeat completed actions."
internal const val PROMPT_REJECTED_MSG = "agy ended before accepting prompt"
private const val STILL_LIMITED_MSG = "Gemini is still limiting requests"

// why: give a cancelled ACP prompt two seconds to yield its terminal record before retiring an unresponsive owner.
private const val CANCEL_ACK_MS = 2_000L

// why: a detached Desktop callback may never arrive. Completed text is in the private tool journal.
private val CALLBACK_RETENTION = 600.seconds
