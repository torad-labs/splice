// NEW: desktop-antigravity (door chat). One live `agy acp` session serving multi-turn Claude
// Desktop Chat HTTP turns through Splice's door. Runs in an empty scratch directory, denies all
// built-in agy filesystem/shell permissions, and allows only our virtual loopback MCP server so
// Desktop Chat's own tools work via pause-and-resume across HTTP requests.
package splice.provider.antigravity.door

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.buildJsonArray
import splice.core.util.LogSink
import splice.core.util.WallClock
import splice.provider.antigravity.AGY_SIGN_IN
import splice.provider.antigravity.AcpConnection
import splice.provider.antigravity.AgentStarted
import splice.provider.antigravity.AgyKeyring
import splice.provider.antigravity.AgyOpen
import splice.provider.antigravity.AgyOpener
import splice.provider.antigravity.AgySession
import splice.provider.antigravity.AgyStartFailure
import splice.provider.antigravity.OpenedSession
import java.io.IOException
import java.nio.file.Path
import kotlin.time.Duration

/** One pooled `agy acp` session serving HTTP turns for one Desktop Chat conversation. */
internal class DoorAgySession(
    agyCommand: List<String>,
    private val scope: CoroutineScope,
    private val io: CoroutineDispatcher,
    private val log: LogSink,
    initialTools: List<AnthropicToolDef>,
    private val clock: WallClock,
    resumeDir: Path? = null,
    keyring: AgyKeyring? = null,
    receipts: DoorReceiptRecovery = DoorReceiptRecovery(resumeDir),
    started: AgentStarted = AgentStarted {},
    limitWaits: List<Duration> = doorLimitWaits,
    private val onSummary: SummaryReceipt? = null,
) : AutoCloseable {
    private val mutex = Mutex()
    private var journal = DoorToolJournal(resumeDir, receipts)
    private var completed: SummaryOwner? = null
    private var summaryClient: String? = null
    private var steer = CompletableDeferred<List<String>>()
    private var running = emptyList<String>()
    private var pausedAt = emptyList<String>()

    @Volatile
    private var toolPause: DesktopToolPause? = null
    val input: DoorInput? get() = state.input

    /** Reservation and transcript interruption are serialized by the engine pool lock. */
    fun reserved(ask: DoorAgyAsk) {
        completed = null
        state.reserveInput(ask.clientSession)
        running = ask.transcript.said
        steer = CompletableDeferred()
    }

    fun reserveSummary(client: String?, ask: DoorAgyAsk, summary: DoorAgyAsk): Boolean {
        val snapshot = state.snapshot()
        if (snapshot.session == null || snapshot.activePrompt != null) return false
        if (snapshot.ended || client == null) return false
        if (completed != ask.summaryOwner(client)) return false
        if (!ask.transcript.continues(snapshot.heard)) return false
        reserved(summary)
        summaryClient = client
        journal = DoorToolJournal(null)
        return true
    }

    fun responseFinished() = state.responseFinished()

    fun interruptFor(ask: DoorAgyAsk) {
        val prefix = ask.transcript.said.dropLast(1)
        if (running.isEmpty()) return
        if (ask.trailingToolResults.isNotEmpty() || ask.transcript.continuation) return
        if (summaryClient != null) {
            if (ask.clientSession == summaryClient) steer.complete(prefix)
            return
        }
        if (!sameTools(ask)) return
        if (prefix.size in running.size..running.size + 1 && ask.transcript.startsWith(running, opener.notes)) {
            steer.complete(prefix)
        }
    }

    private fun queueable(ask: DoorAgyAsk): Boolean {
        if (!sameRecipient(ask) || !awaitingTool) return false
        if (ask.transcript.continuation) return false
        return ask.transcript.startsWith(pausedAt, opener.notes) && sameTools(ask)
    }

    private val bridge = DoorToolBridge(abandoned = AbandonedPrompt(::abandoned))
    private val state = DoorAgySessionState(bridge, log) {
        scope.launch(io) { close() }
    }
    private val owner = DoorOwner(resumeDir, io)
    private val resume = DoorResume(resumeDir, log, initialTools)
    private val opener = DoorSessionOpener(
        DoorChild(agyCommand, scope, io, owner, started, DoorThrottle(log, io, limitWaits)),
        log,
        initialTools,
        bridge,
        state,
        resume,
        keyring,
    )
    private val pages = opener.pages
    private val toolsAtStart = DoorToolSurface(initialTools).contracts()
    private fun sameTools(ask: DoorAgyAsk): Boolean = DoorToolSurface(ask.tools).contracts() == toolsAtStart
    private val localAtStart = initialTools.filter { it.local }.associateBy { it.name }

    @Volatile
    var lastUsedMs: Long = clock()
        private set

    val dead: Boolean get() = state.dead

    /** The HTTP response ended but agy is still waiting for the result of its MCP call. */
    val awaitingTool: Boolean
        get() = toolPause != null ||
            state.snapshot().activePrompt?.let { bridge.outstanding(it.mailbox).isNotEmpty() } == true

    /** The compactor saw the whole outstanding batch, not just one parallel result.
     * A correction can own the reader even with no HTTP response in flight. */
    fun awaitsReport(ids: Set<String>): Boolean {
        val pause = toolPause ?: return false
        return bridge.onlyReads(pause.original.mailbox, ids)
    }

    fun sealReport(ids: Set<String>): Boolean {
        if (!mutex.tryLock()) return false
        try {
            val pause = toolPause ?: return false
            if (pause.reader() != null || journal.pendingContent() != null) return false
            if (!awaitsReport(ids)) return false
            return input?.sealPaused() == true
        } finally {
            mutex.unlock()
        }
    }

    private fun abandoned(mailbox: PromptMailbox) {
        // Retire off the MCP handler thread. Closing the server also stops that handler's executor.
        if (state.abandoned(mailbox) || toolPause?.original?.mailbox === mailbox) scope.launch(io) { close() }
    }

    /** True when this session cannot cleanly continue [ask] and should be replaced by a fresh one. */
    fun needsFreshSession(ask: DoorAgyAsk): Boolean {
        val snapshot = state.snapshot()
        // A callback can answer or miss its mailbox. It cannot replace its owner.
        val reason = replacementReason(snapshot, ask)
        val decision = when {
            reason != null -> "replace=$reason"
            snapshot.activePrompt != null -> "reuse=tool"
            else -> "reuse=warm"
        }
        log("[antigravity] door $decision\n")
        return reason != null
    }

    private fun replacementReason(snapshot: SessionSnapshot, ask: DoorAgyAsk): String? =
        when {
            snapshot.ended -> "ended"
            snapshot.activePrompt != null ->
                if (ask.trailingToolResults.isNotEmpty() || queueable(ask)) null else "pending_tool"
            snapshot.heard.isNotEmpty() && !ask.transcript.continues(snapshot.heard, opener.notes) -> "transcript"
            !sameTools(ask) -> "tool_contract"
            else -> null
        }

    /** Never transfer a pending call between Desktop and a mode or another input owner. */
    private fun sameRecipient(ask: DoorAgyAsk): Boolean =
        input?.session == ask.clientSession &&
            localAtStart.keys == ask.tools.filter { it.local }.map { it.name }.toSet()

    /** A pending tool result resumes the MCP mailbox; it is not another session/prompt. */
    suspend fun dispatch(ask: DoorAgyAsk): DoorAgyDispatch {
        val snapshot = state.snapshot()
        if (snapshot.dead) return DoorAgyDispatch.Ready { DoorAgyTurnResult.Failed(SESSION_CLOSED_MSG) }
        val paused = toolPause?.original ?: snapshot.activePrompt
        if (paused != null) return dispatchPaused(ask, paused)
        val recovered = opener.callback(ask, journal)
        if (recovered != null && !recovered.needsPrompt) return recovered.deliver(state)
        val opened = opener.ensureOpen(ask)
        if (opened is DoorStep.Failed) {
            // A streaming response can render its error after the failed entry has been retired.
            val result = failureResult(opened.failure)
            return DoorAgyDispatch.Ready { result }
        }
        val fresh = state.snapshot().heard.isEmpty()
        if (recovered == null) {
            if (!fresh) journal.acknowledged()
            journal.open(ask)
            journal.finish(ask.trailingToolResults)
        }
        return ready(opener.prepare(journal.replay(ask), fresh), prefix = recovered?.text)
    }

    private fun dispatchPaused(ask: DoorAgyAsk, paused: ActivePrompt): DoorAgyDispatch = when {
        ask.trailingToolResults.isEmpty() && queueable(ask) -> queueBesideTool(ask)
        sameRecipient(ask) && bridge.matchesAll(paused.mailbox, ask.trailingToolResults) -> ready(ask, paused)
        else -> DoorAgyDispatch.Ready { journal.staleResult() }
    }

    private fun queueBesideTool(ask: DoorAgyAsk) = DoorAgyDispatch.Ready { sink ->
        if (ask.transcript.said != pausedAt) {
            toolPause?.returning()
            mutex.withLock {
                journal.queue(ask)
                opener.updateContext(ask, defer = toolPause?.reader() != null)
                toolPause?.let { watch(it) }
            }
        }
        if (awaitingTool) {
            sink.onText("[Splice] I queued your message with the current tool. It will go with the result.")
        } else {
            sink.onText("[Splice] The tool stopped responding. I saved your message for the next turn.")
        }
        DoorAgyTurnResult.Completed(false, false, 0, 0)
    }

    private fun ready(ask: DoorAgyAsk, paused: ActivePrompt? = null, prefix: String? = null) =
        DoorAgyDispatch.Ready { sink ->
            if (prefix != null) sink.onText(prefix + "\n\n")
            if (paused != null) toolPause?.returning()
            mutex.withLock {
                if (state.enterTurn()) runTurn(ask, sink, paused) else DoorAgyTurnResult.Failed(SESSION_CLOSED_MSG)
            }
        }

    private fun reader(session: AgySession, exchange: DesktopToolPause, sink: DoorAgySink): PromptDriver {
        if (sink !== exchange) input?.resume()
        exchange.reader()?.let { return it }
        val tools = PromptTools(pages, journal, opener.throttle, summarizing = summaryClient != null)
        return PromptDriver(session, exchange.original, bridge, sink, tools, steer, state, input)
    }

    /** Only the current owner reads ACP. The matching HTTP callback signals before acquiring
     * the lock, so the reader yields even if Gemini has produced no frames. */
    private fun watch(pause: DesktopToolPause) {
        val port = input ?: return
        val returning = pause.arm()
        if (state.isClosed()) return
        scope.launch(io) {
            if (!pause.waitForForce(port, returning)) return@launch
            mutex.withLock {
                if (toolPause !== pause || state.isClosed()) return@withLock
                val session = state.snapshot().session ?: return@withLock
                var yielded = false
                try {
                    pause.read(returning, reader(session, pause, pause))
                    yielded = !state.dead
                } finally {
                    if (!yielded) close()
                }
            }
        }
    }

    /** Runs one HTTP `/v1/messages` turn against this session (either fresh prompt or tool_result resume). */
    private suspend fun runTurn(
        ask: DoorAgyAsk,
        sink: DoorAgySink,
        paused: ActivePrompt?,
    ): DoorAgyTurnResult {
        var driving: PromptDriver? = null
        var openedMailbox: PromptMailbox? = null
        var settled = false
        try {
            lastUsedMs = clock()
            val activeSession = when (val opened = opener.ensureOpen(ask)) {
                is DoorStep.Ready -> opened.value
                is DoorStep.Failed -> return failureResult(opened.failure)
            }
            val onOpened = MailboxObserver { openedMailbox = it }
            val prompt = when (val prepared = preparePrompt(activeSession, ask, paused, onOpened)) {
                is DoorStep.Ready -> prepared.value
                is DoorStep.Failed -> {
                    // Refusing a stale callback must leave the live prompt and other calls intact.
                    settled = true
                    return failureResult(prepared.failure)
                }
            }
            openedMailbox = prompt.mailbox
            val remaining = bridge.outstanding(prompt.mailbox)
            if (remaining.isNotEmpty()) {
                // Acknowledging this HTTP request releases its reservation. Do not read ACP while
                // waiting for another result from the same batch, or emit the calls a second time.
                sink.onText("[Splice] Received the result. Still waiting for ${remaining.joinToString()}.")
                settled = true
                return DoorAgyTurnResult.Completed(false, false, 0, 0)
            }
            val exchange = toolPause ?: DesktopToolPause(prompt)
            toolPause = null
            val driver = reader(activeSession, exchange, sink)
            driving = driver
            val outcome = exchange.attach(driver, sink, steer)
            lastUsedMs = clock()
            val result = finish(ask, driver, activeSession, outcome)
            settled = true
            return result
        } catch (cancelled: CancellationException) {
            finishCancelled(ask, driving, openedMailbox)
            settled = true
            throw cancelled
        } finally {
            releaseTurn(settled, openedMailbox)
        }
    }

    private fun releaseTurn(settled: Boolean, opened: PromptMailbox?) {
        if (settled) {
            toolPause?.let { watch(it) }
        } else {
            val mailbox = state.snapshot().activePrompt?.mailbox ?: opened
            if (mailbox != null) state.endPrompt(mailbox, "prompt delivery interrupted", markDead = true)
        }
        lastUsedMs = clock()
        if (state.snapshot().activePrompt == null) pages.clear()
        state.exitTurnAndCleanupIfClosed()
        // Settle terminal input before the client can observe the final SSE frame. The
        // reservation's finally also covers admission failures that never ran a driver.
        state.responseFinished()
    }

    private fun finish(
        ask: DoorAgyAsk,
        driver: PromptDriver,
        activeSession: AgySession,
        outcome: DoorAgyTurnResult,
    ): DoorAgyTurnResult {
        if (driver.interruptedAt != null) {
            finishCancelled(ask, driver, driver.active.mailbox)
            return outcome
        }
        if (outcome is DoorAgyTurnResult.Completed && outcome.hasToolUse) {
            pausedAt = ask.transcript.said
            input?.let {
                it.pause()
                toolPause = DesktopToolPause(driver.active)
            }
        }
        val settled = state.settle(outcome, ask, driver.active, driver.answer)
        if (settled is DoorAgyTurnResult.Completed && settled.finalAnswer) {
            journal.settled()
            if (!settled.interrupted) onSummary?.invoke(driver.answer)
            if (summaryClient != null) return settled
            completed = ask.summaryOwner()
            // Live documentation may have changed. A tool callback cannot redefine the opening contract.
            val documented = ask.tools.takeIf { sameTools(ask) }
            resume.completed(ask.conversationKey, state.snapshot().heard, activeSession.id, documented)
        }
        return settled
    }

    private fun finishCancelled(ask: DoorAgyAsk, driver: PromptDriver?, mailbox: PromptMailbox?) {
        if (driver != null) state.report(driver.active)
        if (driver?.cancelled == true && !pages.unread()) {
            state.cancelled(ask, driver.answer, driver.interruptedAt)
        } else {
            state.endPrompt(driver?.active?.mailbox ?: mailbox, "request cancelled", markDead = true)
        }
    }

    override fun close() {
        toolPause?.let {
            it.returning()
            it.output.close()
        }
        try {
            if (state.close()) resume.release()
        } finally {
            owner.retire()
        }
    }

    private fun failureResult(failure: DoorAgyTurnResult.Failed): DoorAgyTurnResult =
        if (state.isClosed()) DoorAgyTurnResult.Failed(SESSION_CLOSED_MSG) else failure

    private suspend fun preparePrompt(
        activeSession: AgySession,
        ask: DoorAgyAsk,
        paused: ActivePrompt?,
        onOpened: MailboxObserver,
    ): DoorStep<ActivePrompt> {
        if (paused == null) {
            opener.offer(ask.tools)
            return startNewPrompt(activeSession, ask, onOpened)
        }
        // Expiry may win after dispatch. Never turn a missed callback into another prompt.
        val delivered = bridge.deliverResults(paused.mailbox, ask, journal) {
            journal.offered(ask.tools)
            opener.offer(ask.tools)
            opener.updateContext(ask, defer = paused.mailbox.detached)
        }
        return if (delivered) DoorStep.Ready(paused) else DoorStep.Failed(journal.staleResult())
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
        if (prompt != null && state.publishPrompt(prompt)) {
            journal.markMessagesSupplied()
            return DoorStep.Ready(prompt)
        }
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

private data class DoorChild(
    val command: List<String>,
    val scope: CoroutineScope,
    val io: CoroutineDispatcher,
    val owner: DoorOwner,
    val started: AgentStarted,
    /** Reads the child's private log, so it also names that log on the child's command line. */
    val throttle: DoorThrottle,
)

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
    val throttle = child.throttle
    private val annotations = DoorNotes()
    val pages = DoorLongMessage(initialTools.mapTo(HashSet()) { it.name })
    private var append = false
    private var resumed = false
    private var lastContext: String? = null
    private var descriptions = initialTools.associate { it.name to it.description }

    @Volatile
    var notes: Map<Int, DoorNote> = emptyMap()
        private set

    fun offer(tools: List<AnthropicToolDef>) {
        bridge.setTools(tools + pages.tool)
    }

    fun canPage(): Boolean = state.snapshot().mcpApplied

    /** Fence the old reader before consulting its checkpoint. A completed answer
     * does not depend on a new process or a functioning provider login. */
    suspend fun callback(ask: DoorAgyAsk, journal: DoorToolJournal): DoorToolJournal.RecoveredAnswer? {
        if (ask.trailingToolResults.isEmpty() || state.snapshot().session != null) return null
        child.owner.acquire(ask.conversationKey)
        journal.open(ask)
        return journal.recovered(ask)
    }

    fun prepare(ask: DoorAgyAsk, fresh: Boolean): DoorAgyAsk {
        pages.bind(ask.transcript)
        val wire = prepareWire(if (fresh) ask.withHistoryImages() else ask, fresh)
        if (DoorPromptSize().overflow(wire, fresh) == null) return wire
        val prepared = pages.prepare(wire, fresh, canPage())
        if (pages.indexed) resume.usedRecords()
        return prepared
    }

    private fun prepareWire(ask: DoorAgyAsk, fresh: Boolean): DoorAgyAsk {
        if (!fresh) {
            updateContext(ask)
            return ask
        }
        val transcript = ask.transcript
        notes = transcript.notes
        if (!append) {
            val prefix = combined(transcript.systemOnlyPrefix, transcript.turnContext)
            return ask.copy(transcript = transcript.copy(systemOnlyPrefix = prefix))
        }
        val system = transcript.systemOnlyPrefix?.substringAfter('\n')?.takeUnless { resumed }
        bridge.armOpeningContext(combined(system, transcript.turnContext), historyForHook(ask))
        lastContext = transcript.turnContext
        return ask.copy(transcript = transcript.copy(systemOnlyPrefix = null, history = null))
    }

    /** A changed Desktop note goes to agy's next invocation without rebuilding the chat or
     *  posting another prompt. A missing note does not erase the one already in the conversation. */
    fun updateContext(ask: DoorAgyAsk, defer: Boolean = false) {
        val transcript = ask.transcript
        val context = transcript.turnContext?.takeUnless { it == lastContext }
        if (context != null) lastContext = context
        val changes = ask.tools.filter { descriptions[it.name] != it.description }
        descriptions = ask.tools.associate { it.name to it.description }
        val docs = changes.takeIf { it.isNotEmpty() }?.joinToString("\n", "Updated tool descriptions:\n") {
            "${it.name}: ${it.description}"
        }
        val revised = annotations.revisions(transcript, notes)
        notes = transcript.notes
        val instructions = combined(context, docs)
        if (instructions != null || revised != null) bridge.armOpeningContext(instructions, revised, defer)
    }

    private fun combined(system: String?, context: String?): String? =
        listOfNotNull(system, context).joinToString("\n\n").ifEmpty { null }

    private fun historyForHook(ask: DoorAgyAsk): String? {
        val raw = ask.transcript.history ?: return null
        val withoutSystem = ask.copy(transcript = ask.transcript.copy(systemOnlyPrefix = null))
        val chosen = if (canPage() && DoorPromptSize().overflow(withoutSystem, fresh = true) != null) {
            pages.indexHistory(withoutSystem.transcript).also {
                if (pages.indexed) resume.usedRecords()
            }.history
        } else {
            raw
        }
        return chosen?.removePrefix(DOOR_HISTORY_PREFIX)?.takeIf { it.isNotBlank() }
    }

    suspend fun ensureOpen(ask: DoorAgyAsk): DoorStep<AgySession> {
        state.snapshot().session?.let { return DoorStep.Ready(it) }
        // Dispatch may be cancelled during initialize, before runTurn owns the mailbox. Release
        // must retire the partially opened process before another turn can claim this entry.
        return try {
            child.owner.acquire(ask.conversationKey)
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
        val content = ask.latestUserContent
        if (snap.closed) return null
        throttle.recovered()
        resume.started()
        throttle.begin()
        return agy.prompt(content, prefix)
    }

    private suspend fun openAgy(ask: DoorAgyAsk): DoorStep<AgySession> {
        bridge.setTools(initialTools)
        val made = resume.workspace(ask.conversationKey)
        val folder = made.path ?: return unusable(made.reason)
        if (!state.publishScratch(made)) return closed()
        val connection = try {
            bridge.installHook(folder)
            child.owner.start {
                AcpConnection(
                    throttle.command(child.command, folder),
                    folder,
                    folder.resolve("agy.err").toFile(),
                    child.scope,
                    child.io,
                    started = child.started,
                )
            } ?: return closed()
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
        val opener = AgyOpener(connection, cwd, OPEN_TIMEOUT_MS)
        val bridged = initialTools.isNotEmpty() || append || hello.httpTools
        val previous = resume.claim(ask)
        val opened = opener.openSession(
            resume = previous,
            hello = hello,
            mcpServers = if (bridged) buildJsonArray { add(bridge.acpServerSpec()) } else JsonArray(emptyList()),
            serverNames = if (bridged) listOf(CHAT_MCP_SERVER) else emptyList(),
            log = log,
        )
        resumed = opened.resumed
        return published(opened, ask, previous)
    }

    private fun published(opened: OpenedSession, ask: DoorAgyAsk, previous: String?): DoorStep<AgySession> {
        return when (val open = opened.open) {
            is AgyOpen.Ready -> {
                val ready = resume.hasHistory(opened.resumed, opened.mcpApplied)
                val heard = if (ready) ask.transcript.said.dropLast(1) else emptyList()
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

// why: gives `agy acp` up to 30 seconds to initialize and connect our virtual loopback MCP server.
private const val OPEN_TIMEOUT_MS = 30_000L
