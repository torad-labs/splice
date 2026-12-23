// Runs GPT's scripts on Splice's engine while Claude Code, through the mod Splice loads, runs their tool calls. The
// client keeps one tool call open for the whole script, so nothing is parked between two requests of the conversation.
package splice.codemode.bridge.clientscripts

import kotlinx.coroutines.sync.withLock
import splice.codemode.bridge.CodeModeBridgeConfig
import splice.codemode.bridge.CodexCodeModeBridge
import splice.codemode.bridge.CodexCodeModeRegistry
import splice.codemode.bridge.state.CodeModeTurnIdentity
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
    private val sessions = ConcurrentHashMap<String, Long>()
    private val identity = CodeModeTurnIdentity()
    private val contexts = registry.contexts

    /** One exec or wait the client is about to be handed. Nothing runs until the mod asks for its first step, so a
     *  call the person refuses never starts. */
    internal fun register(context: ClientScriptContext, call: GatewayCustomCall): String {
        val run =
            ClientScriptRun(UUID.randomUUID().toString(), call, context, identity.conversationId(context.turn))
        run.touchedMs = clock()
        sessions[run.owner] = run.touchedMs
        runs[run.id] = run
        return run.id
    }

    /** [outcome] of a step of [turn]'s conversation as the client should read it. Claude Code takes each answer's input
     *  as the size of the conversation, so a step that measured none repeats the size last measured. */
    internal fun reported(turn: CodexCodeModeBridge.Turn, outcome: TurnOutcome): TurnOutcome =
        contexts.report(identity.turnKey(turn), outcome)

    /** What the client must load before the model reads what [scripts] answered: the tools they found that [turn]
     *  does not offer. */
    internal fun load(scripts: List<String>, turn: CodexCodeModeBridge.Turn): ClientScriptLoader? {
        val missing = scripts.flatMap { outputs.find(it)?.loaded.orEmpty() }.toSet() - turn.tools
        if (missing.isEmpty()) return null
        val step = reported(turn, CodeModeLocalOutcome.success(hasToolUse = true))
        return ClientScriptLoader(scripts.last(), missing, step)
    }

    /** The answer to one message about run [id], or null when this process does not hold it. */
    public suspend fun step(id: String, request: ClientScriptRequest): ClientScriptStep? {
        val run = runs[id] ?: return null
        run.touchedMs = clock()
        return when {
            request.stop -> driver.stop(run)
            request.results.isNotEmpty() -> driver.submit(run, request.results)
            else -> run.observing.withLock { driver.next(run, request.have) }
        }
    }

    /** Lets go of runs nobody reads any more and of conversations long unused. */
    internal fun sweep() {
        val now = clock()
        val unread = now - UNREAD.inWholeMilliseconds
        val unused = now - config.retention.ttl.inWholeMilliseconds
        for (run in runs.values) {
            // A call waiting for the person's approval has not started, and may wait as long as they do.
            val oldest = if (run.startedMs == 0L) unused else unread
            if (run.touchedMs >= oldest || run.observing.isLocked) continue
            runs.remove(run.id)
            driver.abandon(run)
        }
        sessions.filterValues { it < unused }.keys.forEach { owner ->
            sessions.remove(owner)
            engine.closeSession(owner)
        }
        trimOutputs()
    }

    internal fun clear() {
        runs.clear()
        sessions.clear()
        engine.clear()
        // The next daemon goes by the files alone, so what was asked for since the last sweep reaches them now.
        trimOutputs()
    }

    private fun trimOutputs() = outputs.trimBefore(config.clock.millis() - config.retention.ttl.inWholeMilliseconds)
}

// why: a client that reads a script asks again every four minutes at most, so one silent this long has gone.
private val UNREAD = 15.minutes
