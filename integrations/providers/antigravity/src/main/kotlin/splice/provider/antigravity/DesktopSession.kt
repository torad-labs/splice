// NEW: desktop-antigravity (docs/specs/desktop-antigravity.md, decision 3). A Claude Desktop session running on agy:
// what each line Desktop writes does on agy, and what each message agy writes shows in Desktop.
package splice.provider.antigravity

import kotlinx.coroutines.channels.ReceiveChannel
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import splice.core.util.Cancellables
import splice.core.util.JsonScalars
import splice.core.util.SafeFailureText
import splice.core.util.WallClock
import splice.provider.antigravity.hooks.AcpLoginPrompt
import splice.provider.antigravity.hooks.AcpSessionHooks
import splice.provider.antigravity.peer.DesktopPeerInbox
import splice.provider.antigravity.peer.DesktopPeerMessage
import splice.provider.antigravity.peer.DesktopPeerOutcome
import splice.provider.antigravity.skills.SkillInvocation
import splice.provider.antigravity.skills.SkillShelf
import java.util.UUID

/** What a Desktop session has from its start, before agy opens: its local [skills] and Desktop's [out]; and the
 *  [DesktopParts] it builds once the session id is known (either from Desktop's flags or agy's `session/new`). */
internal interface PartsFactory {
    val skills: SkillShelf
    val out: DesktopOut
    fun build(sessionId: String): DesktopParts
}

/** The parts of a Desktop session that outlive its turns. */
internal data class DesktopParts(
    val frames: DesktopFrames,
    val out: DesktopOut,
    val transcript: ClaudeTranscript,
    val record: ClaudeSessionRecord,
    val look: SessionLook,
    val peerInbox: DesktopPeerInbox? = null,
) {
    fun replayUser(line: JsonObject, uuid: String, fallbackContent: JsonElement) {
        out(frames.replay(line, uuid))
        transcript.user(uuid, (line["message"] as? JsonObject)?.get("content") ?: fallbackContent)
    }
}

/** Desktop session driven on agy via [coordinator] and [mcpState]; [clock] times turns. */
internal class DesktopSession(
    private val claude: ClaudeArgs,
    private val partsFactory: PartsFactory,
    private val coordinator: AgyMcpCoordinator,
    private val mcpState: McpState,
    private val bridge: McpBridge,
    private val clock: WallClock,
    private val hooks: AcpSessionHooks = AcpSessionHooks(),
) : SessionControlHost {
    private val acp = AcpDispatch()
    private val lists = DesktopLists()
    private val controls = DesktopControl(this, coordinator, mcpState, lists)

    /** Opens the session record and peer inbox with the session, and closes them (record file, key file, socket) when
     *  the session ends. */
    val lifecycle = SessionLifecycleGate(hooks)

    private val state = DesktopSessionState(lists.usage(null))
    private val invocation = SkillInvocation()

    override val agy: AgySession? get() = state.session
    override val withoutAgy: String get() = state.unusable ?: AGY_ENDED
    override val skills: SkillShelf get() = partsFactory.skills
    override val commands: List<AgyCommand>
        get() = lists.mergeCommands(state.agyCommands.orEmpty(), skills.current.typed)
    override val nativeCommands: Set<String> get() = state.agyCommands.orEmpty().mapTo(HashSet(), AgyCommand::name)

    /** The session's frames; before agy opens, frames under the id Desktop gave, which a control answer (naming no
     *  session) is all they build. */
    override val frames: DesktopFrames
        get() = state.parts?.frames ?: DesktopFrames(claude.sessionId ?: claude.resume.orEmpty())

    /** True once Desktop asked to switch to a non-Antigravity model, so the launch pipe hands off to Claude Code. */
    var switchingOut: Boolean
        get() = state.switchingOut
        private set(value) { state.switchingOut = value }

    /** True when the session should exit cleanly (after switching out and finishing any in-flight turn). */
    val shouldExit: Boolean get() = switchingOut && state.prompts.isEmpty()

    /** agy's messages, or null while there is no agy to hear from. */
    val fromAgy get() = state.session?.incoming

    /** The peer messages waiting for this session, or null while it takes none: no inbox is open, or it is answering.
     *  A message that comes during an answer waits in the inbox and is taken, in its turn, when the answer ends. */
    val fromPeers: ReceiveChannel<DesktopPeerMessage>?
        get() = if (state.peersClosed || state.prompts.isNotEmpty()) null else state.parts?.peerInbox?.incoming

    /** One line Desktop wrote. */
    suspend fun desktop(line: String) {
        val message = JsonScalars.objectOrNull(Json, line) ?: return
        when (JsonScalars.str(message, "type")) {
            "control_request" -> {
                val reply = controls.handle(
                    JsonScalars.str(message, "request_id").orEmpty(),
                    message["request"] as? JsonObject ?: JsonObject(emptyMap()),
                )
                if (reply != null) (state.parts?.out ?: partsFactory.out)(reply)
            }
            "control_response" -> {
                val resp = message["response"] as? JsonObject
                if (!bridge.answered(resp)) state.questions?.answered(state.session, resp)
            }
            "user" -> user(message)
        }
    }

    /** One message agy wrote. */
    override fun agy(message: JsonObject) {
        val active = state.session
        when (val incoming = acp.classify(message, active?.id)) {
            is AcpIncoming.Update -> update(incoming.update)
            is AcpIncoming.Ignore -> Unit
            is AcpIncoming.Permission -> active?.let {
                state.questions?.ask(
                    it,
                    incoming.id,
                    incoming.params,
                    (state.look ?: state.parts?.look)?.permissionMode == BYPASS_MODE,
                )
            }
            is AcpIncoming.Refused -> active?.refuse(incoming.id, incoming.method)
            is AcpIncoming.Answer -> if (state.prompts.remove(incoming.id)) answeredPrompt(incoming.message)
        }
    }

    /** agy's output ended for [reason]: the turn running says so, and every later turn does too. */
    fun agyEnded(reason: String) {
        state.session = null
        state.unusable = reason
        state.questions?.dropped(null)
        if (state.prompts.isEmpty()) {
            state.turn?.closeOpenSubagents()
            return
        }
        state.prompts.clear()
        state.turn?.say(reason)
        finish(reason)
    }

    private suspend fun openAgy(desktopSpecs: List<AgyMcpSpec>): LiveOpenResult {
        // agy can announce even an empty command roster before session/new answers. Classify
        // these frames in order once we know which session opened, before building Desktop's menu.
        val opening = mutableListOf<JsonObject>()
        val sink = object : AgyMessageSink {
            override fun accept(message: JsonObject) {
                if (acp.isOpeningUpdate(message)) opening.add(message) else agy(message)
            }
        }
        val res = coordinator.open(desktopSpecs, sink)
        state.session = res.session
        state.unusable = res.unusable
        if (res.session != null) opening.forEach { agy(it) }
        return res
    }

    override suspend fun ensureOpen(desktopSpecs: List<AgyMcpSpec>): DesktopParts {
        val existing = state.parts
        if (state.opened && existing != null) return existing
        state.opened = true
        val res = openAgy(desktopSpecs)
        val resolvedId = claude.sessionId ?: claude.resume ?: res.session?.id ?: UUID.randomUUID().toString()
        val built = partsFactory.build(resolvedId)
        val agyTurn = AgyTurn(
            built.frames,
            built.out,
            built.transcript,
            mcpState,
            hooks.foreground,
            hooks.foregroundOwner,
        )
        agyTurn.draw.model = built.look.model
        agyTurn.draw.used = state.used
        state.parts = built
        state.turn = agyTurn
        state.questions = AgyQuestions(built.frames, built.out, agyTurn)
        state.look = current
        if (res.modelRefusal != null) runsAnotherModel(res.modelRefusal)
        if (!lifecycle.open(built, resolvedId, fresh = claude.resume == null)) return built
        if (claude.resume != null) state.pendingHandoff = LiveHandoff().prepare(built.transcript.file, res.resumed)
        return built
    }

    /** agy did not take the model Desktop started with ([refusal]): the session names the model agy says it runs
     *  instead, and its first turn tells the person. */
    private fun runsAnotherModel(refusal: String) {
        val running = state.session?.desktopModel ?: return
        syncLook(model = running)
        state.notice = "$refusal; this session runs on $running instead."
    }

    override fun syncLook(model: String?, mode: String?) {
        val base = state.look ?: checkNotNull(state.parts).look
        state.look = base.copy(
            model = model ?: base.model,
            permissionMode = mode ?: base.permissionMode,
            mcpServers = mcpState.initServers(),
        )
        if (model != null) {
            state.turn?.draw?.model = model
            state.notice = null
        }
    }

    override fun announce() {
        val p = checkNotNull(state.parts)
        val now = current
        state.look = now
        p.out(p.frames.init(now))
        state.announced = now
    }

    override fun cancelOrSwitch(switchOut: Boolean) {
        if (switchOut) {
            switchingOut = true
            state.parts?.peerInbox?.handOver()
        }
        if (state.prompts.isNotEmpty()) {
            state.session?.cancel()
            state.questions?.dropped(state.session)
        }
    }

    /** One cross-session peer message (or null once the inbox closed), taken while no answer is running: replays into
     *  Desktop + transcript and prompts agy directly, bypassing [user] so slash-command hooks (e.g. `/login`) never
     *  intercept peer frames. */
    suspend fun peerMessage(message: DesktopPeerMessage?) {
        if (message == null) {
            state.peersClosed = true
            return
        }
        try {
            val delivered = Cancellables.runCatchingCancellable {
                val p = ensureOpen(emptyList())
                val uuid = UUID.randomUUID().toString()
                val content = JsonPrimitive(message.content)
                if (state.session == null) {
                    PeerSubmit.Failed(withoutAgy)
                } else {
                    submitUser(p, message.userFrame(uuid, content), uuid, content, fromPeer = true)
                }
            }
            val outcome = delivered.fold(
                onSuccess = {
                    when (it) {
                        PeerSubmit.Sent -> DesktopPeerOutcome.Delivered
                        is PeerSubmit.Failed -> lost(it.reason)
                    }
                },
                onFailure = { failure -> lost("delivery failed: ${SafeFailureText.render(failure)}") },
            )
            message.outcome.complete(outcome)
        } finally {
            // Only a session that is being stopped leaves the message unsettled here.
            message.outcome.complete(lost(PEER_SESSION_ENDED))
        }
    }

    private fun lost(why: String): DesktopPeerOutcome = DesktopPeerOutcome.Dropped(why)

    private suspend fun user(line: JsonObject) {
        val p = ensureOpen(emptyList())
        val uuid = JsonScalars.str(line, "uuid") ?: UUID.randomUUID().toString()
        val content = (line["message"] as? JsonObject)?.get("content") ?: JsonPrimitive("")
        if (!AcpLoginPrompt.matches(content)) {
            // Until agy announces its roster or answers a prompt, it may still own the typed command.
            val prompt = if (state.agyCommands == null) {
                content
            } else {
                invocation.expand(content, skills.current.typed, nativeCommands)
            }
            submitUser(p, line, uuid, prompt)
            return
        }
        // Desktop's `/login` is answered locally with Console Accounts, never sent to agy.
        p.replayUser(line, uuid, content)
        if (state.prompts.isNotEmpty()) return
        val reply = hooks.login.open()
        begin(p)
        state.turn?.say(reply)
        finish(null)
    }

    /** Replays [line] into Desktop and the transcript as typed, then sends agy [prompt]: a typed line's skill
     *  expansion, or a peer's text exactly as it came. */
    private fun submitUser(
        p: DesktopParts,
        line: JsonObject,
        uuid: String,
        prompt: JsonElement,
        fromPeer: Boolean = false,
    ): PeerSubmit {
        p.replayUser(line, uuid, prompt)
        if (state.prompts.isEmpty()) begin(p)
        val budget = AgyPromptBudget(p.look.cwd, claude.addDirs)
        val acceptsImages = state.session?.acceptsImages ?: true
        val promptBytes = budget.measureTextBytes(prompt, prefixText = null, acceptsImages = acceptsImages)
        if (promptBytes > budget.limitBytes) return tooLong(promptBytes, budget.limitBytes)
        // Only the user's own turn may receive or consume the handoff, sized so handoff + prompt never clips.
        val prepared = if (!fromPeer) state.pendingHandoff.also { state.pendingHandoff = null } else null
        val handoffRoom = (budget.limitBytes - promptBytes - 1L).coerceAtLeast(0L)
        val handoff = prepared?.render(handoffRoom)
        val sent = state.session?.prompt(prompt, handoff)
        return if (sent != null) {
            state.prompts += sent
            PeerSubmit.Sent
        } else {
            val reason = withoutAgy
            if (state.prompts.isEmpty()) {
                state.turn?.say(reason)
                finish(reason)
            }
            PeerSubmit.Failed(reason)
        }
    }

    private fun tooLong(promptBytes: Long, limitBytes: Long): PeerSubmit {
        val reason = "This message is $promptBytes bytes, which exceeds Antigravity's $limitBytes-byte " +
            "prompt limit. Shorten the message or write large content to a workspace file and reference its path."
        state.turn?.say(reason)
        if (state.prompts.isEmpty()) finish(reason)
        return PeerSubmit.Failed(reason)
    }

    /** A turn begins with `system/init`, as each turn of Claude Code's stream-json does, except the first turn after
     *  `initialize` said it while its model, mode, commands and skills still stand (an MCP server that connected in
     *  between is no reason to say it twice). */
    private fun begin(p: DesktopParts) {
        state.startedAt = clock()
        state.usage = lists.usage(null)
        state.stop = null
        val now = current
        if (state.announced?.copy(mcpServers = now.mcpServers) != now) announce()
        state.announced = null
        p.record.write(busy = true)
        state.notice?.let { state.turn?.say(it) }
        state.notice = null
    }

    /** The session as `system/init` says it now: its model and mode, the merged commands, the local skills and the
     *  MCP servers. */
    private val current: SessionLook
        get() = (state.look ?: checkNotNull(state.parts).look).copy(
            commands = commands,
            skills = skills.current.skillNames,
            mcpServers = mcpState.initServers(),
        )

    private fun answeredPrompt(message: JsonObject) {
        val answer = acp.result(message)
        state.stop = answer.stopReason ?: state.stop
        if (state.agyCommands == null) state.agyCommands = emptyList()
        answer.usage?.let { state.usage = lists.usage(it) }
        if (state.prompts.isNotEmpty()) return
        if (answer.failure != null) state.turn?.say(answer.failure)
        finish(answer.failure)
    }

    private fun finish(error: String?) {
        val p = checkNotNull(state.parts)
        val close = when {
            error != null -> TurnClose.FAILED
            state.stop == STOP_CANCELLED -> TurnClose.CANCELLED
            state.stop == STOP_MAX_TURN_REQUESTS -> TurnClose.FAILED
            else -> TurnClose.NORMAL
        }
        state.turn?.end(state.stop.takeUnless { it == STOP_CANCELLED || it == STOP_MAX_TURN_REQUESTS }, close)
        val end = TurnEnd(
            state.stop,
            error,
            clock() - state.startedAt,
            state.usage,
            (state.look ?: p.look).model,
            state.window,
        )
        p.out(p.frames.result(end))
        p.record.write(busy = false)
    }

    private fun update(update: JsonObject) {
        when (acp.sessionUpdate(update)) {
            "available_commands_update" -> lists.commands(update)?.let { roster ->
                state.agyCommands = roster
                state.look = state.look?.copy(commands = commands)
            }
            "usage_update" -> {
                acp.usageUsed(update)?.let {
                    state.used = it
                    state.turn?.draw?.used = it
                }
                acp.usageSize(update)?.let { state.window = it }
            }
            else -> {
                acp.heard(state.session, update)
                if (state.prompts.isNotEmpty()) state.turn?.update(update) else state.turn?.afterTurn(update)
            }
        }
    }
}

private sealed class PeerSubmit {
    data object Sent : PeerSubmit()
    data class Failed(val reason: String) : PeerSubmit()
}

private const val STOP_CANCELLED = "cancelled"
private const val STOP_MAX_TURN_REQUESTS = "max_turn_requests"
private const val AGY_ENDED = "agy has ended"
private const val PEER_SESSION_ENDED = "the session ended while it took this message"
