// Runs GPT's scripts on Splice's engine while Claude Code, through the mod Splice loads, runs their tool calls. The
// client keeps one tool call open for the whole script, so nothing is parked between two requests of the conversation.
package splice.codemode.bridge.clientscripts

import kotlinx.coroutines.sync.withLock
import splice.codemode.bridge.CodeModeBridgeConfig
import splice.codemode.bridge.CodeModeInterruptedCell
import splice.codemode.bridge.CodexCodeModeBridge
import splice.codemode.bridge.CodexCodeModeRegistry
import splice.codemode.bridge.state.CodeModeTurnIdentity
import splice.codemode.bridge.state.lease.CodeModeOwnerExit
import splice.codemode.bridge.stream.CodeModeLocalOutcome
import splice.codemode.bridge.stream.CodeModeRuntimeRun
import splice.core.turn.GatewayCustomCall
import splice.core.turn.TurnOutcome
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap
import kotlin.time.Duration.Companion.minutes

public class ClientScripts internal constructor(
    private val config: CodeModeBridgeConfig,
    host: CodeModeRuntimeRun,
    registry: CodexCodeModeRegistry,
) {
    internal val outputs = ClientScriptOutputs(config.state, config.clock, config.log)
    private val engine = ClientScriptEngine(host, registry)

    // The lease's clock: a laptop that slept did not leave its scripts unread.
    private val clock = config.cellLease.clock
    private val driver = ClientScriptDriver(engine, ClientScriptAnswers(engine, outputs, clock), clock, config.log)
    private val runs = ConcurrentHashMap<String, ClientScriptRun>()
    private val sessions = ConcurrentHashMap<String, Session>()
    private val identity = CodeModeTurnIdentity()
    private val contexts = registry.contexts

    /** One exec or wait the client is about to be handed. Nothing runs until the mod asks for its first step, so a
     *  call the person refuses never starts. */
    internal fun register(context: ClientScriptContext, call: GatewayCustomCall): String {
        val run =
            ClientScriptRun(UUID.randomUUID().toString(), call, context, identity.conversationId(context.turn))
        touch(run)
        runs[run.id] = run
        return run.id
    }

    /** [outcome] of a step of [turn]'s conversation as the client should read it. Claude Code takes each answer's input
     *  as the size of the conversation, so a step that measured none repeats the size last measured. */
    internal fun reported(turn: CodexCodeModeBridge.Turn, outcome: TurnOutcome): TurnOutcome =
        contexts.report(identity.turnKey(turn), outcome)

    /** What the client must load before the model reads what [scripts] answered: the tools they found that [turn]
     *  does not offer. */
    internal fun load(
        scripts: List<String>,
        turn: CodexCodeModeBridge.Turn,
        direct: Set<String>,
    ): ClientScriptLoader? {
        val missing = scripts.flatMap { outputs.find(it)?.loaded.orEmpty() }.toSet() - turn.tools - direct
        if (missing.isEmpty()) return null
        val step = reported(turn, CodeModeLocalOutcome.success(hasToolUse = true))
        return ClientScriptLoader(scripts.last(), missing, step)
    }

    /** The answer to one message about run [id], or null when this process does not hold it. */
    public suspend fun step(id: String, request: ClientScriptRequest): ClientScriptStep? {
        val run = runs.computeIfPresent(id) { _, held -> held.also(::touch) } ?: return null
        return when {
            request.stop -> driver.stop(run)
            request.results.isNotEmpty() -> driver.submit(run, request.results)
            else -> run.observing.withLock { run.deliver(driver.next(run, request.have), request.delivery) }
        }
    }

    /** Ends every script of the conversation [owner], or null when no script of it ran here. */
    internal suspend fun interrupt(owner: String): List<CodeModeInterruptedCell>? {
        if (!sessions.containsKey(owner)) return null
        return driver.interrupt(owner, runs.values.filter { it.owner == owner && it.done == null })
    }

    /** Lets go of runs nobody reads any more, and of conversations long unused or whose client has ended. */
    internal fun sweep() {
        val now = clock()
        val unread = now - UNREAD.inWholeMilliseconds
        val unused = now - config.retention.ttl.inWholeMilliseconds
        sweepRuns(unread, unused)
        sweepSessions(unread, unused)
        trimOutputs()
    }

    private fun sweepRuns(unread: Long, unused: Long) {
        for (id in runs.keys) {
            // Under the entry's lock, as [step] claims a run, so one just asked for is never let go.
            runs.computeIfPresent(id) { _, run ->
                // A call waiting for the person's approval has not started, and may wait as long as they do.
                val oldest = if (run.startedMs == 0L) unused else unread
                if (run.touchedMs >= oldest || run.observing.isLocked) return@computeIfPresent run
                driver.abandon(run)
                null
            }
        }
    }

    private fun sweepSessions(unread: Long, unused: Long) {
        // A client can look ended and still ask, when it runs where its process id cannot be seen: a container.
        for ((owner, session) in sessions) {
            val oldest = if (ended(session)) unread else unused
            if (session.usedMs >= oldest) continue
            // Closed under the entry's lock, so a script registered meanwhile opens its session after this one ends.
            sessions.computeIfPresent(owner) { _, current ->
                if (current !== session) return@computeIfPresent current
                engine.closeSession(owner)
                null
            }
        }
    }

    internal fun clear() {
        runs.clear()
        sessions.clear()
        engine.unread.clear()
        // The next daemon goes by the files alone, so what was asked for since the last sweep reaches them now.
        trimOutputs()
    }

    private fun touch(run: ClientScriptRun) {
        run.touchedMs = clock()
        val client = run.turn.sessionId
        sessions[run.owner] = Session(client, run.touchedMs, config.cellLease.sessionAlive.owner(client))
    }

    /** Claude Code withdraws its registration when it exits normally, so then only its process tells. */
    private fun ended(session: Session): Boolean =
        config.cellLease.sessionAlive(session.clientId)?.not() ?: (session.exit?.confirmed() == true)

    /** The client session a conversation belongs to, when it last sent or read a script, and what tells that the
     *  process it ran in then has exited. */
    private data class Session(val clientId: String, val usedMs: Long, val exit: CodeModeOwnerExit?)

    private fun trimOutputs() = outputs.expireBefore(config.clock.millis() - config.retention.ttl.inWholeMilliseconds)
}

// why: a client that reads a script asks again every four minutes at most, so one silent this long has gone.
private val UNREAD = 15.minutes
