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
import splice.core.util.JsonScalars
import splice.core.util.LogSink
import splice.core.util.WallClock
import splice.provider.antigravity.AGY_SIGN_IN
import splice.provider.antigravity.AcpConnection
import splice.provider.antigravity.AgyFolders
import splice.provider.antigravity.AgyHello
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

    @Volatile
    var lastUsedMs: Long = clock()
        private set

    val dead: Boolean get() = state.dead

    /** True when this session cannot cleanly continue [ask] and should be replaced by a fresh one. */
    fun needsFreshSession(ask: DoorAgyAsk): Boolean {
        val snapshot = state.snapshot()
        val currentPrompt = snapshot.activePrompt
        return when {
            snapshot.closed || snapshot.dead -> true
            currentPrompt != null -> !canResumePrompt(currentPrompt, ask)
            snapshot.processedMessages > 0 && ask.transcript.messageCount <= snapshot.processedMessages -> true
            else -> ask.toolNames.toSet() != toolNamesAtStart
        }
    }

    /** Runs one HTTP `/v1/messages` turn against this session (either fresh prompt or tool_result resume). */
    suspend fun runTurn(ask: DoorAgyAsk, sink: DoorAgySink): DoorAgyTurnResult = mutex.withLock {
        if (!state.enterTurn()) return@withLock DoorAgyTurnResult.Failed(SESSION_CLOSED_MSG)
        var promptForTurn: ActivePrompt? = null
        var openedMailbox: PromptMailbox? = null
        try {
            lastUsedMs = clock()
            val activeSession = opener.ensureOpen(ask)
                ?: return@withLock failureResult("agy session could not be opened")
            bridge.setTools(ask.tools)
            val prompt = preparePrompt(activeSession, ask, MailboxObserver { openedMailbox = it })
                ?: return@withLock failureResult(PROMPT_REJECTED_MSG)
            promptForTurn = prompt
            val driver = PromptDriver(
                agy = activeSession,
                promptId = prompt.id,
                mailbox = prompt.mailbox,
                mcpApplied = state.snapshot().mcpApplied,
                bridge = bridge,
                sink = sink,
                state = state,
            )
            val outcome = driver.drive()
            lastUsedMs = clock()
            state.settle(outcome, ask, prompt)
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
        if (ask.trailingToolResults.isEmpty()) false else bridge.matchesAny(prompt.mailbox, ask.trailingToolResults)

    private fun failureResult(fallback: String): DoorAgyTurnResult =
        DoorAgyTurnResult.Failed(if (state.snapshot().closed) SESSION_CLOSED_MSG else fallback)

    private suspend fun preparePrompt(
        activeSession: AgySession,
        ask: DoorAgyAsk,
        onOpened: MailboxObserver,
    ): ActivePrompt? {
        val snap = state.snapshot()
        val existing = if (snap.closed) null else snap.activePrompt
        return if (existing != null && canResumePrompt(existing, ask)) {
            bridge.supplyResults(existing.mailbox, ask.trailingToolResults)
            existing
        } else {
            if (existing != null) state.endPrompt(existing.mailbox, "replaced by new prompt", markDead = false)
            startNewPrompt(activeSession, ask, onOpened)
        }
    }

    private suspend fun startNewPrompt(
        activeSession: AgySession,
        ask: DoorAgyAsk,
        onOpened: MailboxObserver,
    ): ActivePrompt? {
        val mailbox = bridge.openPrompt() ?: return null
        onOpened(mailbox)
        val promptId = opener.startFreshPrompt(activeSession, ask)
        var created: ActivePrompt? = null
        var failureReason: String? = PROMPT_REJECTED_MSG
        if (promptId != null) {
            val candidate = ActivePrompt(promptId, mailbox)
            if (state.publishPrompt(candidate)) {
                created = candidate
                failureReason = null
            } else {
                failureReason = SESSION_CLOSED_MSG
            }
        }
        if (failureReason != null) bridge.endPrompt(mailbox, failureReason)
        return created
    }

    private fun interface MailboxObserver {
        operator fun invoke(mailbox: PromptMailbox)
    }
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
    suspend fun ensureOpen(ask: DoorAgyAsk): AgySession? {
        val snap = state.snapshot()
        return when {
            snap.closed -> null
            snap.session != null -> snap.session
            else -> openNewSession(ask)
        }
    }

    suspend fun startFreshPrompt(agy: AgySession, ask: DoorAgyAsk): Long? {
        applySelection(agy, ask)
        val snap = state.snapshot()
        val prefix = if (snap.processedMessages == 0) ask.transcript.openingPrefix else null
        val content = ask.latestUserContent ?: JsonPrimitive("")
        return if (snap.closed) null else agy.prompt(content, prefix)
    }

    private suspend fun openNewSession(ask: DoorAgyAsk): AgySession? {
        bridge.setTools(initialTools)
        val folder = makeScratchFolder()
        val conn = folder?.let(::startConnection)
        return if (folder != null && conn != null) {
            initializeAndOpen(AgyOpener(conn, folder.toString(), OPEN_TIMEOUT_MS), ask)
        } else {
            null
        }
    }

    private fun makeScratchFolder(): Path? {
        val made = AgyFolders().make()
        if (made.path == null) {
            state.markDead()
            log("[antigravity] door chat scratch failed: ${made.reason}\n")
            return null
        }
        return if (state.publishScratch(made)) made.path else null
    }

    private suspend fun initializeAndOpen(opener: AgyOpener, ask: DoorAgyAsk): AgySession? {
        val (hello, refusal) = opener.sayHello()
        if (hello == null) {
            state.markDead()
            log("[antigravity] door chat initialize failed: ${refusal ?: AGY_SIGN_IN}\n")
            return null
        }
        return finishOpenSession(opener, hello, ask)
    }

    private fun startConnection(folder: Path): AcpConnection? {
        val created = try {
            AcpConnection(agyCommand, folder, folder.resolve("agy.err").toFile(), scope, io)
        } catch (e: IOException) {
            state.markDead()
            val reason = AgyStartFailure.reason(folder, e)
            log("[antigravity] door chat could not start agy: $reason\n")
            return null
        }
        return if (state.publishConnection(created)) created else null
    }

    private suspend fun finishOpenSession(opener: AgyOpener, hello: AgyHello, ask: DoorAgyAsk): AgySession? {
        val mcpServers = if (initialTools.isNotEmpty()) {
            buildJsonArray { add(bridge.acpServerSpec()) }
        } else {
            JsonArray(emptyList())
        }
        val opened = opener.openSession(
            resume = null,
            hello = hello,
            mcpServers = mcpServers,
            serverNames = if (initialTools.isNotEmpty()) listOf(CHAT_MCP_SERVER) else emptyList(),
            log = log,
        )
        return when (val open = opened.open) {
            is AgyOpen.Ready -> {
                if (!state.publishSession(open.session, opened.mcpApplied)) {
                    null
                } else {
                    applySelection(open.session, ask)
                    if (state.snapshot().closed) null else open.session
                }
            }
            is AgyOpen.Unusable -> {
                state.markDead()
                log("[antigravity] door chat open failed: ${open.reason}\n")
                null
            }
        }
    }

    private suspend fun applySelection(agy: AgySession, ask: DoorAgyAsk) {
        agy.model(ask.model)
        ask.effort?.let { agy.effort(it) }
    }
}

/** Drives one active ACP prompt until it finishes or pauses on bridged MCP tool calls. */
private class PromptDriver(
    private val agy: AgySession,
    private val promptId: Long,
    private val mailbox: PromptMailbox,
    mcpApplied: Boolean,
    private val bridge: DoorToolBridge,
    private val sink: DoorAgySink,
    private val state: DoorAgySessionState,
) {
    private val counts = UsageCounts()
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
        is LoopStep.ToolCall -> {
            if (bridge.isCallPending(mailbox, step.call.id)) pauseForTools(step.call) else null
        }
        is LoopStep.AcpMessage -> handleAcpMessage(step.message)
        LoopStep.BridgeClosed -> DoorAgyTurnResult.Failed(SESSION_CLOSED_MSG)
        LoopStep.AcpClosed -> DoorAgyTurnResult.Failed("agy closed before finishing the turn")
    }

    private suspend fun pauseForTools(first: BridgedToolCall): DoorAgyTurnResult {
        sink.onToolUse(first.id, first.name, first.inputJson)
        var next = receiveNextToolCall()
        while (next != null) {
            if (bridge.isCallPending(mailbox, next.id)) sink.onToolUse(next.id, next.name, next.inputJson)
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
        val method = JsonScalars.str(msg, "method")
        if (method != null) {
            handleAgentMessage(method, msg)
            return null
        }
        if (JsonScalars.long(msg, "id") != promptId) return null
        return DoorPromptReply.read(msg, counts.input, counts.output)
    }

    private suspend fun handleAgentMessage(method: String, msg: JsonObject) {
        val reqId = msg["id"]
        val params = msg["params"] as? JsonObject ?: JsonObject(emptyMap())
        when (method) {
            "session/update" -> handleSessionUpdate(params["update"] as? JsonObject)
            "session/request_permission" -> if (reqId != null) answerPermission(reqId, params)
            else -> if (reqId != null) agy.answer(reqId, null)
        }
    }

    private suspend fun handleSessionUpdate(update: JsonObject?) {
        if (update == null) return
        agy.heard(update)
        when (JsonScalars.str(update, "sessionUpdate")) {
            "agent_thought_chunk" -> {
                val text = JsonScalars.str(update["content"] as? JsonObject, "text").orEmpty()
                if (text.isNotEmpty()) sink.onThinking(text)
            }
            "agent_message_chunk" -> {
                val text = JsonScalars.str(update["content"] as? JsonObject, "text").orEmpty()
                if (text.isNotEmpty()) sink.onText(text)
            }
            "usage_update" -> {
                val used = JsonScalars.long(update, "used") ?: 0L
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
private const val PROMPT_REJECTED_MSG = "agy ended before accepting prompt"
