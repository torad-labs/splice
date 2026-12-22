// NEW: composes the opt-in Codex code-mode protocol bridge and its bounded collaborators.
package splice.codemode.bridge

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import splice.codemode.bridge.callbacks.CodeModeClientResults
import splice.codemode.bridge.catalog.CodeModeTurnCatalog
import splice.codemode.bridge.clientscripts.ClientScriptContext
import splice.codemode.bridge.clientscripts.ClientScriptHistory
import splice.codemode.bridge.clientscripts.ClientScriptInterceptor
import splice.codemode.bridge.clientscripts.ClientScriptResults
import splice.codemode.bridge.clientscripts.ClientScriptSweep
import splice.codemode.bridge.clientscripts.ClientScripts
import splice.codemode.bridge.history.CodeModeHistorySweep
import splice.codemode.bridge.history.CodeModeUpstreamHistory
import splice.codemode.bridge.state.CodeModeSessionEnd
import splice.codemode.bridge.state.diagnostics.CodeModeNativeRetirement
import splice.codemode.bridge.state.kept.CodeModeKeptStore
import splice.codemode.bridge.state.kept.LiveCodeModeKeptStore
import splice.codemode.bridge.state.retention.CodeModeHandover
import splice.codemode.bridge.stream.CodeModeRoundInterceptor
import splice.codemode.bridge.stream.CodeModeRuntimeRun
import splice.core.turn.GatewayCustomCall
import splice.upstream.RoundInterceptor
import splice.upstream.codemode.CodeModeManual
import splice.upstream.codemode.CodeModeResult
import splice.upstream.codemode.availability.CodeModeAvailabilityPlan
import kotlin.time.Duration
import kotlin.time.Duration.Companion.minutes

// why: how often a head's code-mode records are swept with no turn (V4-287). A record goes within
// this long of its ttl, and a dead session's parked cell is reclaimed on the next sweep.
private val SWEEP_INTERVAL: Duration = 5.minutes

/** Codex-only protocol bridge. It schedules client tools but never executes them. [sweepInterval] is
 *  how often its records are swept on a timer (V4-287), shorter only in a test. */
public class CodexCodeModeBridge(
    private val config: CodeModeBridgeConfig,
    sweepInterval: Duration = SWEEP_INTERVAL,
) {
    public data class Turn(
        val sessionId: String,
        val conversationKey: String,
        val model: String,
        val tools: Set<String>,
        val toolResults: List<CodeModeResult> = emptyList(),
        /** How the results' images and legacy markers render (V4-179). */
        val rendering: CodeModeResultRendering = CodeModeResultRendering(),
        /** V4-388: each client tool's description, for the cell's `ALL_TOOLS`. */
        /** Raw, current-execution schemas and metadata, including the enabled ranked discovery function. */
        val catalog: CodeModeTurnCatalog = CodeModeTurnCatalog(),
    ) {
        val descriptions: Map<String, String> get() = catalog.descriptions
        val toolDefinitions: List<CodeModeManual.NestedTool> get() = catalog.definitions
        val toolPolicy: CodeModeToolPolicy get() = catalog.policy
    }

    private val json = Json {
        encodeDefaults = true
        ignoreUnknownKeys = true
    }
    private val run = CodeModeRuntimeRun(config.runtimes)
    internal val registry = CodexCodeModeRegistry(
        config,
        json,
        sweepInterval,
        closeSession = CodeModeSessionEnd(run::closeSession),
    )

    /** The scripts a client with Splice's script mod runs itself. */
    public val clientScripts: ClientScripts = ClientScripts(config, run, registry)
    private val clientScriptSweep = ClientScriptSweep(clientScripts, config.log)
    private val clientScriptHistory = ClientScriptHistory(json, clientScripts.outputs)
    private val retirement = CodeModeNativeRetirement(registry.changes::retireNative)
    private val wire = CodexCodeModeWire(json, config.log, retirement, config.state.replayReasoning)
    private val validation = CodexCodeModeValidation(config)
    internal val mcpSearch = config.state.mcpSearch
    internal val machine = CodexCodeModeMachine(config, registry, validation)
    private val history = CodeModeUpstreamHistory(json, config.state, config.log, config.retention.bytes)
    private val historySweep = CodeModeHistorySweep(history.kept, config)
    internal val driver =
        CodexCodeModeDriver(
            config,
            run,
            registry,
            wire,
            validation,
            machine,
            history,
        )
    internal val resume = CodexCodeModeResume(registry, wire, validation, machine, driver)
    internal val controller = CodexCodeModeTurn(registry, wire, driver, resume, machine, validation, config)
    private val ending = Any()

    /** #525: the head retired and has not had its last stop yet ([onProviderStop]). */
    private var finishing = false

    /** #525: the provider's stop arrived while the head was finishing its kept turns; the head's stop makes it. */
    private var providerStopDue = false
    private val handover = CodeModeHandover(
        registry,
        controller.locks,
        CodeModeSessionEnd { key ->
            driver.streams.stop(key)
            history.forget(key)
        },
        config.log,
    )

    init {
        require(config.retention.perConversation?.let { it > 0 } != false) {
            "code-mode retention.perConversation must be positive"
        }
        require(config.retention.records?.let { it > 0 } != false) { "code-mode retention.records must be positive" }
        require(config.retention.bytes > 0) { "code-mode retention.bytes must be positive" }
        require(config.retention.ttl.isPositive()) { "code-mode ttl must be positive" }
        require(sweepInterval.isPositive()) { "code-mode sweepInterval must be positive" }
        require(config.bounds.maxSourceChars > 0) { "code-mode maxSourceChars must be positive" }
        require(config.bounds.maxOutputChars > 0) { "code-mode maxOutputChars must be positive" }
        require(config.bounds.maxCalls?.let { it > 0 } != false) { "code-mode maxCalls must be positive" }
        require(config.bounds.maxRounds?.let { it > 0 } != false) { "code-mode maxRounds must be positive" }
        historySweep.start()
        clientScriptSweep.start()
    }

    /** [turn]'s scripts go to the client whole, each as one tool call. */
    internal fun clientInterceptor(turn: Turn, results: ClientScriptResults): RoundInterceptor =
        ClientScriptInterceptor(ClientScriptContext(turn, results), clientScripts, wire)

    /** The scripts the client ran, back in the request as the calls the model made. */
    internal fun restoreClientScripts(request: JsonObject): JsonObject = clientScriptHistory.restore(request)

    internal fun clientScriptResults(rendering: CodeModeClientResults): ClientScriptResults =
        ClientScriptResults(json, rendering)

    /** Repository-level maintenance surface (census, age-trim, clear) for this live Code Mode head. */
    public fun keptStore(): CodeModeKeptStore =
        LiveCodeModeKeptStore(config.state, registry, history, controller.locks, clientScripts.outputs)

    public fun interceptor(
        turn: Turn,
        initialOuter: GatewayCustomCall? = null,
        disableParallel: Boolean,
    ): RoundInterceptor {
        val admitted = turn.copy(
            toolResults = turn.toolResults.map(validation::admit),
            rendering = turn.rendering.copy(legacy = turn.rendering.legacy.map(validation::admit)),
        )
        return CodeModeRoundInterceptor(admitted, initialOuter, disableParallel, wire, controller, driver.streams)
    }

    public fun injectTool(request: JsonObject, clientTools: Set<String>): JsonObject =
        injectTool(request, clientTools, CodeModeToolPolicy())

    public fun injectTool(request: JsonObject, clientTools: Set<String>, policy: CodeModeToolPolicy): JsonObject =
        if (availability(policy).codeMode) wire.injectTool(request, clientTools, policy) else request

    /** The same typed preflight used by dispatch, without starting a host or touching conversation history. */
    public fun availability(policy: CodeModeToolPolicy): CodeModeAvailabilityPlan = controller.availability.plan(policy)

    /** Explicit authenticated user action; foreground cancellation alone never calls this operation. */
    public suspend fun interruptActiveCells(sessionId: String, conversationKey: String): CodeModeInterruptOutcome =
        splice.codemode.bridge.stream.interrupt.CodeModeConversationInterrupts(
            registry,
        ).interrupt(sessionId, conversationKey)

    /** #525 (2026-11-12): the head retires and finishes the turns it is answering beside the next daemon. The
     *  conversations those turns belong to run on here until their last turn ends; every other one is stopped now
     *  and is the next daemon's from here on ([CodeModeHandover]). */
    public fun onHeadRetire() {
        synchronized(ending) { finishing = true }
        historySweep.stop()
        val held = handover.retire()
        (history.kept.hot() - held).forEach(history::forget)
    }

    public fun onHeadStop() {
        val last = synchronized(ending) {
            finishing = false
            providerStopDue.also { providerStopDue = false }
        }
        if (last) registry.timed.finish { stopHead() } else stopHead()
    }

    private fun stopHead() {
        driver.streams.stop()
        try {
            registry.onHeadStop()
        } finally {
            clientScripts.clear()
            // Head stop releases child JVM workers even when the final durable write needs a retry.
            // The reusable provider opens a fresh runtime after its next start.
            run.end()
        }
    }

    /** Ends daemon ownership, unlike a reusable head stop. Unsaved evidence retains its retry owner.
     *
     *  #525: a hand-over ends the daemon's probe scope, and the provider with it, as soon as the heads have retired
     *  (Daemon.retire), while this head is still finishing the turns it kept. Stopping here ended every one of them:
     *  on Nov 12, 2026 a retiring daemon kept two turns and failed both 18 ms after its control plane closed. So
     *  after a retire the provider's stop waits for the head's own last stop, which then ends ownership. */
    public fun onProviderStop() {
        historySweep.stop()
        clientScriptSweep.stop()
        val waits = synchronized(ending) { finishing.also { if (it) providerStopDue = true } }
        if (!waits) registry.timed.finish { stopHead() }
    }
}
