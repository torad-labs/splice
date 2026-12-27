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
import splice.provider.antigravity.AGY_SIGN_IN
import splice.provider.antigravity.AcpConnection
import splice.provider.antigravity.AcpDispatch
import splice.provider.antigravity.AcpIncoming
import splice.provider.antigravity.AgyKeyring
import splice.provider.antigravity.AgyOpen
import splice.provider.antigravity.AgyOpener
import splice.provider.antigravity.AgySession
import splice.provider.antigravity.AgyStartFailure
import splice.provider.antigravity.OpenedSession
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
    resumeDir: Path? = null,
    keyring: AgyKeyring? = null,
) : AutoCloseable {
    private val mutex = Mutex()
    private val bridge = DoorToolBridge()
    private val state = DoorAgySessionState(bridge, log)
    private val resume = DoorResume(resumeDir, log, initialTools)
    private val opener = DoorSessionOpener(
        DoorChild(agyCommand, scope, io),
        log,
        initialTools,
        bridge,
        state,
        resume,
        keyring,
    )
    private val pages = opener.pages
    private val toolsAtStart = initialTools.associateBy { it.name }
    private val localAtStart = initialTools.filter { it.local }.associateBy { it.name }

    @Volatile
    var lastUsedMs: Long = clock()
        private set

    val dead: Boolean get() = state.dead

    /** The HTTP response ended but agy is still waiting for the result of its MCP call. */
    val awaitingTool: Boolean get() = state.snapshot().activePrompt != null

    /** True when this session cannot cleanly continue [ask] and should be replaced by a fresh one. */
    fun needsFreshSession(ask: DoorAgyAsk): Boolean {
        val snapshot = state.snapshot()
        val currentPrompt = snapshot.activePrompt
        val local = ask.tools.filter { it.local }.associateBy { it.name }
        return when {
            snapshot.closed || snapshot.dead -> true
            // Never transfer a pending call between Desktop and a mode. agy caches descriptions at session/new.
            currentPrompt != null -> localAtStart.keys != local.keys || !canResumePrompt(currentPrompt, ask)
            snapshot.heard.isNotEmpty() && !ask.transcript.continues(snapshot.heard) -> true
            else -> ask.tools.associateBy { it.name } != toolsAtStart
        }
    }

    /** A pending tool result resumes the MCP mailbox; it is not another session/prompt. */
    suspend fun dispatch(ask: DoorAgyAsk): DoorAgyDispatch {
        if (state.snapshot().activePrompt != null) return ready(ask)
        val opened = opener.ensureOpen(ask)
        if (opened is DoorStep.Failed) {
            // A streaming response can render its error after the failed entry has been retired.
            val result = failureResult(opened.failure)
            return DoorAgyDispatch.Ready { result }
        }
        val fresh = state.snapshot().heard.isEmpty()
        val wire = opener.forWire(ask)
        val overflow = DoorPromptSize().overflow(wire, fresh) ?: return ready(wire)
        if (!opener.canPage()) {
            state.markDead()
            return overflow
        }
        return ready(pages.prepare(wire, fresh))
    }

    private fun ready(ask: DoorAgyAsk) = DoorAgyDispatch.Ready { sink -> runTurn(ask, sink) }

    /** Runs one HTTP `/v1/messages` turn against this session (either fresh prompt or tool_result resume). */
    private suspend fun runTurn(ask: DoorAgyAsk, sink: DoorAgySink): DoorAgyTurnResult = mutex.withLock {
        if (!state.enterTurn()) return@withLock DoorAgyTurnResult.Failed(SESSION_CLOSED_MSG)
        var driving: PromptDriver? = null
        var openedMailbox: PromptMailbox? = null
        try {
            lastUsedMs = clock()
            val activeSession = when (val opened = opener.ensureOpen(ask)) {
                is DoorStep.Ready -> opened.value
                is DoorStep.Failed -> return@withLock failureResult(opened.failure)
            }
            opener.offer(ask.tools)
            val onOpened = MailboxObserver { openedMailbox = it }
            val prompt = when (val prepared = preparePrompt(activeSession, ask, onOpened)) {
                is DoorStep.Ready -> prepared.value
                is DoorStep.Failed -> return@withLock failureResult(prepared.failure)
            }
            openedMailbox = prompt.mailbox
            val driver = PromptDriver(
                agy = activeSession,
                prompt = prompt,
                mcpApplied = state.snapshot().mcpApplied,
                bridge = bridge,
                sink = sink,
                pages = pages,
                state = state,
            )
            driving = driver
            val outcome = driver.drive()
            lastUsedMs = clock()
            val settled = state.settle(outcome, ask, prompt, driver.answer)
            if (reusable(settled)) {
                resume.completed(ask.conversationKey, state.snapshot().heard, activeSession.id)
            }
            settled
        } catch (cancelled: CancellationException) {
            finishCancelled(ask, driving, openedMailbox)
            throw cancelled
        } finally {
            lastUsedMs = clock()
            if (state.snapshot().activePrompt == null) pages.clear()
            state.exitTurnAndCleanupIfClosed()
        }
    }

    private fun reusable(outcome: DoorAgyTurnResult): Boolean {
        if (outcome !is DoorAgyTurnResult.Completed) return false
        return !outcome.hasToolUse && !outcome.incomplete
    }

    private fun finishCancelled(ask: DoorAgyAsk, driver: PromptDriver?, mailbox: PromptMailbox?) {
        if (driver?.cancelled == true && !pages.unread()) {
            state.cancelled(ask, driver.answer)
        } else {
            state.endPrompt(mailbox, "request cancelled", markDead = true)
        }
    }

    override fun close() {
        if (state.close()) resume.release()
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
            startNewPrompt(activeSession, ask, onOpened)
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

private data class DoorChild(val command: List<String>, val scope: CoroutineScope, val io: CoroutineDispatcher)

/** Opens and configures the underlying `agy acp` process for a [DoorAgySession]. */
private class DoorSessionOpener(
    private val child: DoorChild,
    private val log: LogSink,
    private val initialTools: List<AnthropicToolDef>,
    private val bridge: DoorToolBridge,
    private val state: DoorAgySessionState,
    private val resume: DoorResume,
    private val keyring: AgyKeyring?,
) {
    val pages = DoorLongMessage(initialTools.mapTo(HashSet()) { it.name })
    private var append = false

    fun offer(tools: List<AnthropicToolDef>) {
        bridge.setTools(tools + pages.tool)
    }

    fun canPage(): Boolean = state.snapshot().mcpApplied

    fun forWire(ask: DoorAgyAsk): DoorAgyAsk {
        if (!append && !canPage()) return ask
        val transcript = ask.transcript
        val system = transcript.systemOnlyPrefix.takeUnless { append }
        val full = listOfNotNull(system, transcript.fullHistory).takeIf { it.isNotEmpty() }?.joinToString("\n\n")
        return ask.copy(transcript = transcript.copy(openingPrefix = full, systemOnlyPrefix = system))
    }

    suspend fun ensureOpen(ask: DoorAgyAsk): DoorStep<AgySession> {
        state.snapshot().session?.let { return DoorStep.Ready(it) }
        // Dispatch may be cancelled during initialize, before runTurn owns the mailbox. Release
        // must retire the partially opened process before another turn can claim this entry.
        return try {
            openWithRetry(ask)
        } finally {
            if (state.snapshot().session == null) state.markDead()
        }
    }

    private suspend fun openWithRetry(ask: DoorAgyAsk): DoorStep<AgySession> {
        var result = openAgy(ask)
        val signedOut = (result as? DoorStep.Failed)?.failure?.signedOut == true
        if (signedOut && keyring?.retry() == true) {
            if (state.retryOpen()) {
                resume.release()
                result = openAgy(ask)
            }
        }
        return result
    }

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
        if (snap.closed) return null
        resume.started()
        return agy.prompt(content, prefix)
    }

    private suspend fun openAgy(ask: DoorAgyAsk): DoorStep<AgySession> {
        bridge.setTools(initialTools)
        val made = resume.workspace(ask.conversationKey)
        val folder = made.path ?: return unusable(made.reason)
        if (!state.publishScratch(made)) return closed()
        val connection = try {
            AcpConnection(child.command, folder, folder.resolve("agy.err").toFile(), child.scope, child.io)
        } catch (e: IOException) {
            return unusable("agy could not be started (${AgyStartFailure.reason(folder, e)})")
        }
        return if (state.publishConnection(connection)) openSession(connection, folder, ask) else closed()
    }

    private suspend fun openSession(
        connection: AcpConnection,
        folder: Path,
        ask: DoorAgyAsk,
    ): DoorStep<AgySession> {
        val cwd = folder.toString()
        val (hello, refusal) = AgyOpener(connection, cwd, OPEN_TIMEOUT_MS).sayHello()
        if (hello == null) return unusable(refusal ?: AGY_SIGN_IN)
        append = hello.append
        offer(initialTools)
        val system = ask.transcript.systemOnlyPrefix?.substringAfter('\n')?.takeIf { append }
        val opener = AgyOpener(connection, cwd, OPEN_TIMEOUT_MS, system)
        val bridged = initialTools.isNotEmpty() || append || hello.httpTools
        val previous = resume.claim(ask)
        val opened = opener.openSession(
            resume = previous,
            hello = hello,
            mcpServers = if (bridged) buildJsonArray { add(bridge.acpServerSpec()) } else JsonArray(emptyList()),
            serverNames = if (bridged) listOf(CHAT_MCP_SERVER) else emptyList(),
            log = log,
        )
        return published(opened, ask, previous)
    }

    private fun published(opened: OpenedSession, ask: DoorAgyAsk, previous: String?): DoorStep<AgySession> {
        return when (val open = opened.open) {
            is AgyOpen.Ready -> {
                val heard = if (opened.resumed) ask.transcript.said.dropLast(1) else emptyList()
                log("[antigravity] door session resumed=${opened.resumed} matched=${previous != null} append=$append\n")
                val published = state.publishSession(open.session, opened.mcpApplied, heard)
                if (published) DoorStep.Ready(open.session) else closed()
            }
            is AgyOpen.Unusable -> unusable(open.reason)
        }
    }

    /** agy runs no turn here, for [reason]: the person is told, and the next turn starts another agy. */
    private fun unusable(reason: String): DoorStep.Failed {
        log("[antigravity] door chat could not open agy\n")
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
    private val pages: DoorLongMessage,
    private val state: DoorAgySessionState,
) {
    var cancelled = false
        private set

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
        val page = pages.answer(call)
        if (page != null || pages.unread()) {
            val reply = page ?: DoorToolAnswer("Read the remaining message pages first.", true)
            val result = BridgedToolResult(call.id, listOf(DoorToolRpc.text(reply.text)), reply.error)
            bridge.supplyResults(mailbox, listOf(result))
            return false
        }
        val handler = sink.localTools[call.name]
        if (handler == null) {
            sink.onToolUse(call.id, call.name, JsonWire.string(call.input))
            return true
        }
        val answer = handler.answer(call.input)
        val status = if (answer.error) "reported an error" else "finished"
        val receipt = "\n[Splice] ${call.name} $status.\n"
        said.append(receipt)
        sink.onText(receipt)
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
            cancelled = withTimeoutOrNull(CANCEL_ACK_MS) { cancellationAcknowledged() } == true
        }
    }

    /** Consume the old prompt's terminal record before the next prompt can see any of its output. */
    private suspend fun cancellationAcknowledged(): Boolean {
        for (message in agy.incoming) {
            when (val incoming = acp.classify(message)) {
                is AcpIncoming.Answer -> if (incoming.id == promptId) {
                    return acp.result(incoming.message).stopReason == "cancelled"
                }
                is AcpIncoming.Permission -> agy.answer(incoming.id, null)
                is AcpIncoming.Refused -> agy.refuse(incoming.id, incoming.method)
                is AcpIncoming.Update, AcpIncoming.Ignore -> Unit
            }
        }
        return false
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
        if (result is DoorAgyTurnResult.Completed && pages.unread()) {
            if (goOn("Read the remaining message pages before answering.")) return null
            return DoorAgyTurnResult.Failed("Gemini did not finish reading the message")
        }
        return if (DoorPromptReply.isBroken(result) && goOn()) null else result
    }

    /** Asks agy to go on with the turn it gave up, in the session that holds the question and every tool result. */
    private fun goOn(instruction: String = GO_ON): Boolean {
        if (continuations == MAX_CONTINUATIONS) return false
        continuations += 1
        val next = agy.prompt(JsonPrimitive(instruction)) ?: return false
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
                if (pages.unread()) return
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

// why: give a cancelled ACP prompt two seconds to yield its terminal record before retiring an unresponsive owner.
private const val CANCEL_ACK_MS = 2_000L
