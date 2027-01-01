// Synchronized lifecycle state and teardown fencing for one pooled DoorAgySession.
package splice.provider.antigravity.door

import splice.core.util.Cancellables
import splice.core.util.HandledFailures
import splice.core.util.LogSink
import splice.provider.antigravity.AcpConnection
import splice.provider.antigravity.AgyScratch
import splice.provider.antigravity.AgySession

internal data class ActivePrompt(
    val id: Long,
    val mailbox: PromptMailbox,
    val attempts: PromptAttempts = PromptAttempts(),
    val effectStart: Map<String, Int> = emptyMap(),
) {
    val usage = PromptUsage()
}

internal data class SessionSnapshot(
    val closed: Boolean,
    val dead: Boolean,
    val session: AgySession?,
    val mcpApplied: Boolean,
    val activePrompt: ActivePrompt?,
    val heard: List<String>,
) {
    val ended: Boolean get() = closed || dead
}

private class PendingTeardown(
    private val connection: AcpConnection?,
    private val scratch: AgyScratch?,
) {
    fun run(bridge: DoorToolBridge?, log: LogSink): Boolean {
        if (bridge != null) {
            HandledFailures.recordResult(
                Cancellables.runCatchingBestEffort { bridge.close() },
                "antigravity.door_session.close_bridge",
                log,
            )
        }
        val ended = connection?.let { owner ->
            Cancellables.runCatchingBestEffort { owner.closeAndAwaitExit() }.also {
                HandledFailures.recordResult(it, "antigravity.door_session.close_connection", log)
            }
        }
        if (ended == null || ended.getOrNull() == true) scratch?.remove(log)
        if (ended?.getOrNull() == false) log("[antigravity] child exit unconfirmed, skipping native resume\n")
        return ended?.getOrNull() == true
    }
}

/** Synchronizes [DoorAgySession] lifecycle fields and fences resource teardown against in-flight turns. */
internal class DoorAgySessionState(
    private val bridge: DoorToolBridge,
    private val log: LogSink,
    private val retireIdle: Runnable,
) {
    private val lock = Any()
    private var scratch: AgyScratch? = null
    private var connection: AcpConnection? = null
    private var session: AgySession? = null
    private var mcpApplied: Boolean = false
    private var activePrompt: ActivePrompt? = null
    private var port: DoorInput? = null

    /** What agy's session holds: the conversation of the last turn it completed, with its own answer; empty before
     *  the first. */
    private var heard: List<String> = emptyList()
    private val digests = DoorDigests()
    private var turnRunning: Boolean = false
    private var closed: Boolean = false
    private var unusable: Boolean = false

    /** True once no further turn can run here: a turn left agy unusable, or agy ended by itself, even between turns. */
    val dead: Boolean get() = synchronized(lock) { unusable || session?.ended == true }

    val input: DoorInput? get() = synchronized(lock) { port }

    /** A matching tool callback borrows the original port. A warm conversation with no
     * outstanding prompt starts a new turn even when the CLI session is unchanged. */
    fun reserveInput(client: String?) = synchronized(lock) {
        if (!dead && activePrompt == null) port = client?.let(::DoorInput)
    }

    /** Detach before returning the pool slot. Receipt listeners may re-enter the gateway. */
    fun responseFinished() {
        val finished = synchronized(lock) {
            if (!dead && activePrompt != null) return
            port.also { port = null }
        }
        finished?.close()
    }

    fun failureResult(failure: DoorAgyTurnResult.Failed): DoorAgyTurnResult =
        if (isClosed()) DoorAgyTurnResult.Failed(SESSION_CLOSED_MSG) else failure

    fun isClosed(): Boolean = synchronized(lock) { closed }

    fun snapshot(): SessionSnapshot = synchronized(lock) {
        SessionSnapshot(closed, dead, session, mcpApplied, activePrompt, heard)
    }

    fun retryOpen(): Boolean {
        val teardown = synchronized(lock) { takeTeardownLocked(removeScratch = true) }
        return teardown.run(bridge = null, log = log)
    }

    /** A timeout from an older mailbox must never retire a newer prompt. */
    fun abandoned(mailbox: PromptMailbox): Boolean = synchronized(lock) {
        if (activePrompt?.mailbox !== mailbox) return@synchronized false
        activePrompt = null
        unusable = true
        true
    }

    fun markDead() {
        synchronized(lock) { unusable = true }
    }

    fun enterTurn(): Boolean = synchronized(lock) {
        if (closed || unusable) return@synchronized false
        turnRunning = true
        true
    }

    fun exitTurnAndCleanupIfClosed() {
        val teardown = synchronized(lock) {
            turnRunning = false
            if (!closed) null else takeTeardownLocked(removeScratch = true)
        }
        teardown?.run(bridge, log)
    }

    fun close(): Boolean {
        val finished: DoorInput?
        val teardown = synchronized(lock) {
            closed = true
            unusable = true
            finished = port
            port = null
            takeTeardownLocked(removeScratch = !turnRunning)
        }
        if (finished != null) {
            HandledFailures.recordResult(
                Cancellables.runCatchingBestEffort { finished.close() },
                "antigravity.door_session.close_input",
                log,
            )
        }
        return teardown.run(bridge, log)
    }

    fun publishScratch(made: AgyScratch): Boolean {
        val accepted = synchronized(lock) {
            if (closed) {
                false
            } else {
                scratch = made
                true
            }
        }
        if (!accepted) made.remove(log)
        return accepted
    }

    fun publishConnection(created: AcpConnection): Boolean {
        val accepted = synchronized(lock) {
            if (closed) {
                false
            } else {
                connection = created
                true
            }
        }
        if (!accepted) {
            val dir = synchronized(lock) { scratch.also { scratch = null } }
            PendingTeardown(created, dir).run(bridge = null, log = log)
        }
        return accepted
    }

    fun publishSession(opened: AgySession, applied: Boolean, resumed: List<String> = emptyList()): Boolean {
        val child = synchronized(lock) {
            if (closed) return false
            heard = resumed
            session = opened
            mcpApplied = applied
            connection
        }
        // A child can die while the client owns a tool and no driver is reading EOF.
        // Watch only a successfully opened session, never the discarded keyring probe.
        child?.afterExit {
            val retire = synchronized(lock) {
                if (session !== opened) return@afterExit
                unusable = true
                !turnRunning && activePrompt != null
            }
            if (retire) retireIdle.run()
        }
        return true
    }

    fun publishPrompt(prompt: ActivePrompt): Boolean = synchronized(lock) {
        if (closed) {
            false
        } else {
            activePrompt = prompt
            true
        }
    }

    fun endPrompt(mailbox: PromptMailbox?, reason: String, markDead: Boolean) {
        synchronized(lock) {
            if (mailbox == null || activePrompt?.mailbox === mailbox) activePrompt = null
            if (markDead) unusable = true
        }
        if (mailbox != null) bridge.endPrompt(mailbox, reason)
    }

    /** Acknowledged cancellation retains only the prefix the next request can prove it shares. */
    fun cancelled(ask: DoorAgyAsk, answer: String, prefix: List<String>? = null) {
        synchronized(lock) {
            activePrompt = null
            val said = ask.transcript.said
            val partial = said + digests.answer(answer)
            heard = if (prefix == said || answer.isEmpty()) said else partial
        }
    }

    /** Records how the turn [ask] on [prompt] came out, having said [answer]. */
    fun settle(
        outcome: DoorAgyTurnResult,
        ask: DoorAgyAsk,
        prompt: ActivePrompt,
        answer: String,
    ): DoorAgyTurnResult = when (outcome) {
        is DoorAgyTurnResult.Completed -> settleCompleted(outcome, ask, prompt, answer)
        is DoorAgyTurnResult.Failed -> {
            report(prompt)
            endPrompt(prompt.mailbox, outcome.message, markDead = true)
            outcome
        }
    }

    private fun settleCompleted(
        outcome: DoorAgyTurnResult.Completed,
        ask: DoorAgyAsk,
        prompt: ActivePrompt,
        answer: String,
    ): DoorAgyTurnResult {
        if (outcome.hasToolUse) {
            if (!isClosed()) return prompt.usage.forClient(outcome)
            bridge.endPrompt(prompt.mailbox, "session closed")
            return DoorAgyTurnResult.Failed(SESSION_CLOSED_MSG)
        }
        synchronized(lock) {
            if (activePrompt?.mailbox === prompt.mailbox) activePrompt = null
            if (!closed) heard = ask.transcript.said + digests.answer(answer)
        }
        report(prompt)
        bridge.endPrompt(prompt.mailbox, "prompt completed")
        return prompt.usage.forClient(outcome)
    }

    fun pausedCorrection(status: String) {
        log("[antigravity] paused correction $status\n")
    }

    fun report(prompt: ActivePrompt) {
        log(prompt.attempts.summary(prompt.usage.observed))
    }

    private fun takeTeardownLocked(removeScratch: Boolean): PendingTeardown {
        activePrompt = null
        mcpApplied = false
        session = null
        val conn = connection.also { connection = null }
        val dir = if (removeScratch || conn != null) scratch.also { scratch = null } else null
        return PendingTeardown(conn, dir)
    }
}

internal const val SESSION_CLOSED_MSG = "agy session is closed"
