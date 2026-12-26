// NEW: desktop-antigravity (door chat). One live `agy acp` session serving multi-turn Claude
// Desktop Chat HTTP turns through Splice's door. Runs in an empty scratch directory, denies all
// built-in agy filesystem/shell permissions, and allows only our virtual loopback MCP server so
// Desktop Chat's own tools work via pause-and-resume across HTTP requests.
package splice.provider.antigravity.door

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.selects.select
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonArray
import splice.core.util.JsonWire
import splice.core.util.LogSink
import splice.core.util.WallClock
import splice.provider.antigravity.AGY_PROMPT_TOO_LONG_PREFIX
import splice.provider.antigravity.AGY_SIGN_IN
import splice.provider.antigravity.AcpConnection
import splice.provider.antigravity.AcpDispatch
import splice.provider.antigravity.AcpIncoming
import splice.provider.antigravity.AgyFolders
import splice.provider.antigravity.AgyOpen
import splice.provider.antigravity.AgyOpener
import splice.provider.antigravity.AgySession
import splice.provider.antigravity.AgyStartFailure
import java.io.IOException
import java.nio.file.Path

/** One pooled `agy acp` session serving HTTP turns for one Desktop Chat conversation. */
internal class DoorAgySession(
    agyCommand: List<String>,
    scope: CoroutineScope,
    io: CoroutineDispatcher,
    log: LogSink,
    initialTools: List<AnthropicToolDef>,
    private val clock: WallClock,
) : AutoCloseable {
    private val mutex = Mutex()
    private val bridge = DoorToolBridge()
    private val state = DoorAgySessionState(bridge, log)
    private val opener = DoorSessionOpener(agyCommand, scope, io, log, initialTools, bridge, state)
    private val toolNamesAtStart: Set<String> = initialTools.mapTo(HashSet()) { it.name }
    private val localAtStart = initialTools.filter { it.local }.associateBy { it.name }

    @Volatile
    var lastUsedMs: Long = clock()
        private set

    val dead: Boolean get() = state.dead

    /** True when this session cannot cleanly continue [ask] and should be replaced by a fresh one. */
    fun needsFreshSession(ask: DoorAgyAsk): Boolean {
        val snapshot = state.snapshot()
        val currentPrompt = snapshot.activePrompt
        val local = ask.tools.filter { it.local }.associateBy { it.name }
        return when {
            snapshot.closed || snapshot.dead -> true
            // Never transfer a pending call between Desktop and a mode. agy caches descriptions at session/new.
            currentPrompt != null -> localAtStart.keys != local.keys || !canResumePrompt(currentPrompt, ask)
            localAtStart != local -> true
            snapshot.heard.isNotEmpty() && !ask.transcript.continues(snapshot.heard) -> true
            else -> ask.toolNames.toSet() != toolNamesAtStart
        }
    }

    /** A pending tool result resumes the MCP mailbox; it is not another session/prompt. */
    fun dispatch(ask: DoorAgyAsk): DoorAgyDispatch {
        val snap = state.snapshot()
        if (snap.activePrompt == null) {
            val overflow = DoorPromptSize().overflow(ask, fresh = snap.heard.isEmpty())
            if (overflow != null) {
                if (snap.session == null) state.markDead()
                return overflow
            }
        }
        return DoorAgyDispatch.Ready { sink -> runTurn(ask, sink) }
    }

    /** Runs one HTTP `/v1/messages` turn against this session (either fresh prompt or tool_result resume). */
    private suspend fun runTurn(ask: DoorAgyAsk, sink: DoorAgySink): DoorAgyTurnResult = mutex.withLock {
        if (!state.enterTurn()) return@withLock DoorAgyTurnResult.Failed(SESSION_CLOSED_MSG)
        var promptForTurn: ActivePrompt? = null
        var openedMailbox: PromptMailbox? = null
        try {
            lastUsedMs = clock()
            val activeSession = when (val opened = opener.ensureOpen()) {
                is DoorStep.Ready -> opened.value
                is DoorStep.Failed -> return@withLock failureResult(opened.failure)
            }
            bridge.setTools(ask.tools)
            val onOpened = MailboxObserver { openedMailbox = it }
            val prompt = when (val prepared = preparePrompt(activeSession, ask, onOpened)) {
                is DoorStep.Ready -> prepared.value
                is DoorStep.Failed -> return@withLock failureResult(prepared.failure)
            }
            promptForTurn = prompt
            val driver = PromptDriver(
                agy = activeSession,
                prompt = prompt,
                mcpApplied = state.snapshot().mcpApplied,
                bridge = bridge,
                sink = sink,
                state = state,
            )
            val outcome = driver.drive()
            lastUsedMs = clock()
            state.settle(outcome, ask, prompt, driver.answer)
        } catch (cancelled: CancellationException) {
            withContext(NonCancellable) {
                state.endPrompt(promptForTurn?.mailbox ?: openedMailbox, "request cancelled", markDead = true)
            }
            throw cancelled
        } finally {
            lastUsedMs = clock()
            state.exitTurnAndCleanupIfClosed()
        }
    }

    override fun close() {
        state.close()
    }

    private fun canResumePrompt(prompt: ActivePrompt, ask: DoorAgyAsk): Boolean =
        ask.trailingToolResults.isNotEmpty() &&
            bridge.matchesAll(prompt.mailbox, ask.trailingToolResults)

    private fun failureResult(failure: DoorAgyTurnResult.Failed): DoorAgyTurnResult =
        if (state.isClosed()) DoorAgyTurnResult.Failed(SESSION_CLOSED_MSG) else failure

    private suspend fun preparePrompt(
        activeSession: AgySession,
        ask: DoorAgyAsk,
        onOpened: MailboxObserver,
    ): DoorStep<ActivePrompt> {
        val snap = state.snapshot()
        val existing = if (snap.closed) null else snap.activePrompt
        return if (existing != null && canResumePrompt(existing, ask)) {
            bridge.supplyResults(existing.mailbox, ask.trailingToolResults)
            DoorStep.Ready(existing)
        } else {
            if (existing != null) state.endPrompt(existing.mailbox, "replaced by new prompt", markDead = false)
            val overflow = DoorPromptSize().overflow(ask, fresh = state.snapshot().heard.isEmpty())
            if (overflow != null) {
                DoorStep.Failed(DoorAgyTurnResult.Failed("$AGY_PROMPT_TOO_LONG_PREFIX: ${overflow.bytes} bytes"))
            } else {
                startNewPrompt(activeSession, ask, onOpened)
            }
        }
    }

    private suspend fun startNewPrompt(
        activeSession: AgySession,
        ask: DoorAgyAsk,
        onOpened: MailboxObserver,
    ): DoorStep<ActivePrompt> {
        val refusal = opener.applySelection(activeSession, ask)
        if (refusal != null) return DoorStep.Failed(DoorAgyTurnResult.Failed(refusal))
        val mailbox = bridge.openPrompt() ?: return DoorStep.Failed(DoorAgyTurnResult.Failed(SESSION_CLOSED_MSG))
        onOpened(mailbox)
        val prompt = opener.startFreshPrompt(activeSession, ask)?.let { ActivePrompt(it, mailbox) }
        if (prompt != null && state.publishPrompt(prompt)) return DoorStep.Ready(prompt)
        val reason = if (prompt == null) PROMPT_REJECTED_MSG else SESSION_CLOSED_MSG
        bridge.endPrompt(mailbox, reason)
        return DoorStep.Failed(DoorAgyTurnResult.Failed(reason))
    }

    private fun interface MailboxObserver {
        operator fun invoke(mailbox: PromptMailbox)
    }
}

/** What a step towards a turn came to: what the turn goes on with, or the failure it ends in. */
private sealed class DoorStep<out T> {
    data class Ready<out T>(val value: T) : DoorStep<T>()

    data class Failed(val failure: DoorAgyTurnResult.Failed) : DoorStep<Nothing>()
}

/** Opens and configures the underlying `agy acp` process for a [DoorAgySession]. */
private class DoorSessionOpener(
    private val agyCommand: List<String>,
    private val scope: CoroutineScope,
    private val io: CoroutineDispatcher,
    private val log: LogSink,
    private val initialTools: List<AnthropicToolDef>,
    private val bridge: DoorToolBridge,
    private val state: DoorAgySessionState,
) {
    suspend fun ensureOpen(): DoorStep<AgySession> = state.snapshot().session?.let { DoorStep.Ready(it) } ?: openAgy()

    /** Puts [agy] on the model and effort [ask] names. Null once it runs that model, else why the turn cannot go on:
     *  answering on another model would put the chosen one's name on its words. */
    suspend fun applySelection(agy: AgySession, ask: DoorAgyAsk): String? {
        val refusal = agy.model(ask.model)
        if (refusal != null) return refusal
        ask.effort?.let { agy.effort(it) }?.let { log("[antigravity] door chat keeps agy's own effort: $it\n") }
        return null
    }

    fun startFreshPrompt(agy: AgySession, ask: DoorAgyAsk): Long? {
        val snap = state.snapshot()
        val prefix = if (snap.heard.isEmpty()) ask.transcript.openingPrefix else null
        val content = ask.latestUserContent ?: JsonPrimitive("")
        return if (snap.closed) null else agy.prompt(content, prefix)
    }

    private suspend fun openAgy(): DoorStep<AgySession> {
        bridge.setTools(initialTools)
        val made = AgyFolders().make()
        val folder = made.path ?: return unusable(made.reason)
        if (!state.publishScratch(made)) return closed()
        val connection = try {
            AcpConnection(agyCommand, folder, folder.resolve("agy.err").toFile(), scope, io)
        } catch (e: IOException) {
            return unusable("agy could not be started (${AgyStartFailure.reason(folder, e)})")
        }
        return if (state.publishConnection(connection)) openSession(connection, folder) else closed()
    }

    private suspend fun openSession(connection: AcpConnection, folder: Path): DoorStep<AgySession> {
        val opener = AgyOpener(connection, folder.toString(), OPEN_TIMEOUT_MS)
        val (hello, refusal) = opener.sayHello()
        if (hello == null) return unusable(refusal ?: AGY_SIGN_IN)
        val bridged = initialTools.isNotEmpty()
        val opened = opener.openSession(
            resume = null,
            hello = hello,
            mcpServers = if (bridged) buildJsonArray { add(bridge.acpServerSpec()) } else JsonArray(emptyList()),
            serverNames = if (bridged) listOf(CHAT_MCP_SERVER) else emptyList(),
            log = log,
        )
        return when (val open = opened.open) {
            is AgyOpen.Ready ->
                if (state.publishSession(open.session, opened.mcpApplied)) DoorStep.Ready(open.session) else closed()
            is AgyOpen.Unusable -> unusable(open.reason)
        }
    }

    /** agy runs no turn here, for [reason]: the person is told, and the next turn starts another agy. */
    private fun unusable(reason: String): DoorStep.Failed {
        state.markDead()
        log("[antigravity] door chat could not open agy: $reason\n")
        return DoorStep.Failed(DoorAgyTurnResult.Failed(reason, signedOut = reason == AGY_SIGN_IN))
    }

    private fun closed() = DoorStep.Failed(DoorAgyTurnResult.Failed(SESSION_CLOSED_MSG))
}

/** Drives one active ACP prompt until it finishes or pauses on bridged MCP tool calls. */
private class PromptDriver(
    private val agy: AgySession,
    prompt: ActivePrompt,
    mcpApplied: Boolean,
    private val bridge: DoorToolBridge,
    private val sink: DoorAgySink,
    private val state: DoorAgySessionState,
) {
    private val mailbox = prompt.mailbox
    private var promptId = prompt.id
    private var continuations = 0
    private val counts = UsageCounts()
    private val said = StringBuilder()

    /** What agy has said to the person in this HTTP turn. */
    val answer: String get() = said.toString()
    private val acp = AcpDispatch()
    private val permission = DoorToolPermission(mcpApplied)

    suspend fun drive(): DoorAgyTurnResult {
        var pausedForTools = false
        try {
            val outcome = stepLoop()
            pausedForTools = outcome is DoorAgyTurnResult.Completed && outcome.hasToolUse
            return outcome
        } catch (cancelled: CancellationException) {
            if (!pausedForTools) cancelOnDisconnect()
            throw cancelled
        }
    }

    private suspend fun stepLoop(): DoorAgyTurnResult {
        var result: DoorAgyTurnResult? = null
        while (result == null) {
            result = if (state.isClosed()) {
                DoorAgyTurnResult.Failed(SESSION_CLOSED_MSG)
            } else {
                advanceStep(nextStep())
            }
        }
        return result
    }

    private suspend fun advanceStep(step: LoopStep): DoorAgyTurnResult? = when (step) {
        is LoopStep.ToolCall -> if (forward(step.call)) pauseForTools() else null
        is LoopStep.AcpMessage -> handleAcpMessage(step.message)
        LoopStep.BridgeClosed -> DoorAgyTurnResult.Failed(SESSION_CLOSED_MSG)
        LoopStep.AcpClosed -> DoorAgyTurnResult.Failed("agy closed before finishing the turn")
    }

    /** Only Desktop-owned calls pause HTTP. Local results complete the same authenticated MCP exchange. */
    private suspend fun forward(call: BridgedToolCall): Boolean {
        if (!bridge.isCallPending(mailbox, call.id)) return false
        val handler = sink.localTools[call.name]
        if (handler == null) {
            sink.onToolUse(call.id, call.name, JsonWire.string(call.input))
            return true
        }
        val answer = handler.answer(call.input)
        val result = BridgedToolResult(call.id, listOf(DoorToolRpc.text(answer.text)), answer.error)
        bridge.supplyResults(mailbox, listOf(result))
        return false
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
                inputTokens = counts.input,
                outputTokens = counts.output,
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
            agy.cancel()
        }
    }

    private suspend fun nextStep(): LoopStep = select {
        mailbox.calls.onReceiveCatching { res ->
            val call = res.getOrNull()
            if (call == null) LoopStep.BridgeClosed else LoopStep.ToolCall(call)
        }
        agy.incoming.onReceiveCatching { res ->
            val msg = res.getOrNull()
            if (msg == null) LoopStep.AcpClosed else LoopStep.AcpMessage(msg)
        }
    }

    private suspend fun handleAcpMessage(msg: JsonObject): DoorAgyTurnResult? {
        val incoming = acp.classify(msg)
        if (incoming is AcpIncoming.Answer) return promptReply(incoming)
        handleSideEffect(incoming)
        return null
    }

    /** The turn's result; null while it goes on. */
    private fun promptReply(incoming: AcpIncoming.Answer): DoorAgyTurnResult? {
        if (incoming.id != promptId) return null
        val result = DoorPromptReply.read(incoming.message, counts.input, counts.output)
        return if (DoorPromptReply.isBroken(result) && goOn()) null else result
    }

    /** Asks agy to go on with the turn it gave up, in the session that holds the question and every tool result. */
    private fun goOn(): Boolean {
        if (continuations == MAX_CONTINUATIONS) return false
        continuations += 1
        val next = agy.prompt(JsonPrimitive(GO_ON)) ?: return false
        promptId = next
        return state.publishPrompt(ActivePrompt(next, mailbox))
    }

    private suspend fun handleSideEffect(incoming: AcpIncoming) {
        when (incoming) {
            is AcpIncoming.Update -> handleSessionUpdate(incoming.update)
            is AcpIncoming.Permission -> answerPermission(incoming.id, incoming.params)
            is AcpIncoming.Refused -> agy.answer(incoming.id, null)
            is AcpIncoming.Answer, AcpIncoming.Ignore -> Unit
        }
    }

    private suspend fun handleSessionUpdate(update: JsonObject) {
        acp.heard(agy, update)
        when (acp.sessionUpdate(update)) {
            "agent_thought_chunk" -> acp.contentText(update).takeIf(String::isNotEmpty)?.let { sink.onThinking(it) }
            "agent_message_chunk" -> acp.contentText(update).takeIf(String::isNotEmpty)?.let {
                said.append(it)
                sink.onText(it)
            }
            "usage_update" -> {
                val used = acp.usageUsed(update) ?: 0L
                if (used > 0L) counts.input = used
            }
        }
    }

    /** Allows only registered tools from our virtual Desktop Chat MCP server, one call at a time; declines everything
     *  else (including native tools, colliding names/suffixes, and requests lacking a one-time allow option). */
    private fun answerPermission(reqId: JsonElement, params: JsonObject) {
        agy.answer(reqId, permission.decide(params, bridge.registeredToolNames()))
    }

    private data class UsageCounts(var input: Long = 0L, var output: Long = 0L)

    private sealed class LoopStep {
        data class ToolCall(val call: BridgedToolCall) : LoopStep()
        data class AcpMessage(val message: JsonObject) : LoopStep()
        data object BridgeClosed : LoopStep()
        data object AcpClosed : LoopStep()
    }
}

// why: gives `agy acp` up to 30 seconds to initialize and connect our virtual loopback MCP server.
private const val OPEN_TIMEOUT_MS = 30_000L

// why: short coalescing window to collect parallel MCP tool calls emitted together by agy into one tool_use turn.
private const val PARALLEL_TOOL_BATCH_MS = 40L

// why: agy has tried each prompt five times itself, so this is up to twenty tries at one reply.
private const val MAX_CONTINUATIONS = 3
private const val GO_ON = "Continue the interrupted turn from the last completed step. Use the existing conversation " +
    "and tool results. Do not repeat completed actions."
private const val PROMPT_REJECTED_MSG = "agy ended before accepting prompt"
