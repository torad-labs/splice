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
    log: LogSink,
    initialTools: List<AnthropicToolDef>,
    private val clock: WallClock,
    resumeDir: Path? = null,
    keyring: AgyKeyring? = null,
    receipts: DoorReceiptRecovery = DoorReceiptRecovery(resumeDir),
    started: AgentStarted = AgentStarted {},
    limitWaits: List<Duration> = doorLimitWaits,
) : AutoCloseable {
    private val mutex = Mutex()
    private val journal = DoorToolJournal(resumeDir, receipts)
    private var steer = CompletableDeferred<List<String>>()
    private var running = emptyList<String>()
    private var pausedAt = emptyList<String>()
    var input: DoorInput? = null
        private set

    /** Both reservation methods are serialized by the engine pool lock. */
    fun reserved(ask: DoorAgyAsk) {
        input = ask.clientSession?.let(::DoorInput)
        running = ask.transcript.said
        steer = CompletableDeferred()
    }

    fun interruptFor(ask: DoorAgyAsk) {
        val prefix = ask.transcript.said.dropLast(1)
        if (running.isEmpty()) return
        if (ask.trailingToolResults.isNotEmpty() || ask.transcript.continuation) return
        if (!sameTools(ask)) return
        if (prefix.size in running.size..running.size + 1 && ask.transcript.startsWith(running, opener.notes)) {
            steer.complete(prefix)
        }
    }

    private fun intervening(ask: DoorAgyAsk): Boolean =
        ask.trailingToolResults.isEmpty() && !ask.transcript.continuation &&
            ask.transcript.startsWith(pausedAt, opener.notes) && sameTools(ask)
    private val bridge = DoorToolBridge(abandoned = AbandonedPrompt(::abandoned))
    private val state = DoorAgySessionState(bridge, log)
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
    private val toolsAtStart = initialTools.map(AnthropicToolDef::contract)
    private fun sameTools(ask: DoorAgyAsk): Boolean = ask.tools.map(AnthropicToolDef::contract) == toolsAtStart
    private val localAtStart = initialTools.filter { it.local }.associateBy { it.name }

    @Volatile
    var lastUsedMs: Long = clock()
        private set

    val dead: Boolean get() = state.dead

    /** The HTTP response ended but agy is still waiting for the result of its MCP call. */
    val awaitingTool: Boolean
        get() = state.snapshot().activePrompt?.let { bridge.outstanding(it.mailbox).isNotEmpty() } == true

    private fun abandoned(mailbox: PromptMailbox) {
        // Retire off the MCP handler thread. Closing the server also stops that handler's executor.
        if (state.abandoned(mailbox)) scope.launch(io) { close() }
    }

    /** True when this session cannot cleanly continue [ask] and should be replaced by a fresh one. */
    fun needsFreshSession(ask: DoorAgyAsk): Boolean {
        val snapshot = state.snapshot()
        val currentPrompt = snapshot.activePrompt
        val local = ask.tools.filter { it.local }.associateBy { it.name }
        return when {
            snapshot.closed || snapshot.dead -> true
            // Never transfer a pending call between Desktop and a mode. agy caches descriptions at session/new.
            currentPrompt != null ->
                localAtStart.keys != local.keys || !canContinuePause(currentPrompt, ask)
            snapshot.heard.isNotEmpty() && !ask.transcript.continues(snapshot.heard, opener.notes) -> true
            else -> !sameTools(ask)
        }
    }

    private fun canContinuePause(prompt: ActivePrompt, ask: DoorAgyAsk): Boolean =
        bridge.outstanding(prompt.mailbox).isNotEmpty() && (canResumePrompt(prompt, ask) || intervening(ask))

    /** A pending tool result resumes the MCP mailbox; it is not another session/prompt. */
    suspend fun dispatch(ask: DoorAgyAsk): DoorAgyDispatch {
        if (state.snapshot().activePrompt != null) {
            if (intervening(ask)) return queueBesideTool(ask)
            return ready(ask)
        }
        val opened = opener.ensureOpen(ask)
        if (opened is DoorStep.Failed) {
            // A streaming response can render its error after the failed entry has been retired.
            val result = failureResult(opened.failure)
            return DoorAgyDispatch.Ready { result }
        }
        val fresh = state.snapshot().heard.isEmpty()
        if (!fresh) journal.acknowledged()
        journal.open(ask)
        journal.finish(ask.trailingToolResults)
        val replayed = journal.replay(ask)
        pages.bind(replayed.transcript)
        val wire = opener.prepareWire(replayed, fresh)
        if (DoorPromptSize().overflow(wire, fresh) == null) return ready(wire)
        val prepared = pages.prepare(wire, fresh, opener.canPage())
        if (pages.indexed) resume.usedRecords()
        return ready(prepared)
    }

    private fun queueBesideTool(ask: DoorAgyAsk) = DoorAgyDispatch.Ready { sink ->
        if (ask.transcript.said != pausedAt) {
            journal.queue(ask)
            opener.updateContext(ask)
        }
        if (awaitingTool) {
            sink.onText("[Splice] I queued your message with the current tool. It will go with the result.")
        } else {
            sink.onText("[Splice] The tool stopped responding. I saved your message for the next turn.")
        }
        DoorAgyTurnResult.Completed(false, false, 0, 0)
    }

    private fun ready(ask: DoorAgyAsk) = DoorAgyDispatch.Ready { sink -> runTurn(ask, sink) }

    /** Runs one HTTP `/v1/messages` turn against this session (either fresh prompt or tool_result resume). */
    private suspend fun runTurn(ask: DoorAgyAsk, sink: DoorAgySink): DoorAgyTurnResult = mutex.withLock {
        if (!state.enterTurn()) return@withLock DoorAgyTurnResult.Failed(SESSION_CLOSED_MSG)
        var driving: PromptDriver? = null
        var openedMailbox: PromptMailbox? = null
        var settled = false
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
            val remaining = bridge.outstanding(prompt.mailbox)
            if (remaining.isNotEmpty()) {
                // Acknowledging this HTTP request releases its reservation. Do not read ACP while
                // waiting for another result from the same batch, or emit the calls a second time.
                sink.onText("[Splice] Received the result. Still waiting for ${remaining.joinToString()}.")
                settled = true
                return@withLock DoorAgyTurnResult.Completed(false, false, 0, 0)
            }
            val driver = PromptDriver(
                agy = activeSession,
                prompt = prompt,
                bridge = bridge,
                sink = sink,
                tools = PromptTools(pages, journal, opener.throttle),
                steer = steer,
                input = input,
                state = state,
            )
            driving = driver
            val outcome = driver.drive()
            lastUsedMs = clock()
            finish(ask, driver, activeSession, outcome).also { settled = true }
        } catch (cancelled: CancellationException) {
            finishCancelled(ask, driving, openedMailbox)
            settled = true
            throw cancelled
        } finally {
            retireInterrupted(settled, openedMailbox)
            releaseTurn()
        }
    }

    private fun releaseTurn() {
        lastUsedMs = clock()
        if (state.snapshot().activePrompt == null) pages.clear()
        state.exitTurnAndCleanupIfClosed()
    }

    private fun retireInterrupted(settled: Boolean, opened: PromptMailbox?) {
        if (settled) return
        // No driver remains to drain a prompt after a failed SSE, local call or receipt write.
        val mailbox = state.snapshot().activePrompt?.mailbox ?: opened ?: return
        state.endPrompt(mailbox, "prompt delivery interrupted", markDead = true)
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
        if (outcome is DoorAgyTurnResult.Completed && outcome.hasToolUse) pausedAt = ask.transcript.said
        val settled = state.settle(outcome, ask, driver.active, driver.answer)
        if (reusable(settled)) {
            journal.settled()
            resume.completed(ask.conversationKey, state.snapshot().heard, activeSession.id)
        }
        return settled
    }

    private fun reusable(outcome: DoorAgyTurnResult): Boolean {
        if (outcome !is DoorAgyTurnResult.Completed) return false
        return !outcome.hasToolUse && !outcome.incomplete
    }

    private fun finishCancelled(ask: DoorAgyAsk, driver: PromptDriver?, mailbox: PromptMailbox?) {
        if (driver?.cancelled == true && !pages.unread()) {
            state.cancelled(ask, driver.answer, driver.interruptedAt)
        } else {
            state.endPrompt(driver?.active?.mailbox ?: mailbox, "request cancelled", markDead = true)
        }
    }

    override fun close() {
        try {
            if (state.close()) resume.release()
        } finally {
            owner.retire()
        }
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
            opener.updateContext(ask)
            bridge.deliverResults(existing.mailbox, ask, journal)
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

    fun prepareWire(ask: DoorAgyAsk, fresh: Boolean): DoorAgyAsk {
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
    fun updateContext(ask: DoorAgyAsk) {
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
        if (instructions != null || revised != null) bridge.armOpeningContext(instructions, revised)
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
