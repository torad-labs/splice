package splice.codemode.bridge.clientscripts

import kotlinx.coroutines.sync.Mutex
import kotlinx.serialization.json.JsonElement
import splice.codemode.bridge.CodexCodeModeBridge
import splice.codemode.bridge.stream.CodeModeNativeInvocation
import splice.codemode.bridge.stream.native.CodeModeSearchCell
import splice.core.turn.GatewayCustomCall
import splice.upstream.codemode.CodeModeStep
import splice.upstream.codemode.NativeCodeModeCell
import splice.upstream.codemode.NativeCodeModeHistory
import splice.upstream.codemode.NativeYieldBuffer

/** An engine cell with the exec that started it. A yielded cell is held between the exec and each wait on it, and
 *  what it reports meanwhile goes to the run that [reader] names. */
internal class ClientScriptCell(val callId: String) {
    @Volatile var reader: ClientScriptRun? = null

    @Volatile var engine: NativeCodeModeCell? = null

    fun update(turn: CodexCodeModeBridge.Turn) {
        (engine as? CodeModeSearchCell)?.update(turn)
    }
}

/** What one turn's scripts run with: the tools it offers and how it renders their answers. */
internal data class ClientScriptContext(val turn: CodexCodeModeBridge.Turn, val results: ClientScriptResults)

/** One exec or wait the client is running. [observing] admits one reader of its next step at a time; results are
 *  handed in beside it, so a call that finishes early reaches the script while another still runs. */
internal class ClientScriptRun(
    val id: String,
    val call: GatewayCustomCall,
    val context: ClientScriptContext,
    /** The conversation's engine session, where `store()` keeps its values from one script to the next. */
    val owner: String,
) {
    val turn: CodexCodeModeBridge.Turn get() = context.turn
    val observing: Mutex = Mutex()
    private val yielded = NativeYieldBuffer()

    @Volatile var touchedMs: Long = 0L

    @Volatile var startedMs: Long = 0L

    /** When this run's current observation has lasted as long as the model asked for; a result starts a new one. */
    @Volatile var yieldsAtMs: Long = 0L
        private set

    @Volatile var invocation: CodeModeNativeInvocation? = null

    @Volatile var cell: ClientScriptCell? = null

    @Volatile var awaitingSlot: Boolean = false

    @Volatile var stopped: Boolean = false

    /** The finished answer, given again to a reader that lost the first one. */
    @Volatile var done: String? = null

    private val monitor = Any()
    private val waiting = LinkedHashMap<String, ClientScriptCall>()
    private var recipient: String? = null
    private val notified = mutableListOf<String>()
    private val history = NativeCodeModeHistory()
    private val media = mutableListOf<JsonElement>()
    private val loaded = LinkedHashSet<String>()
    private var answers = 0

    fun issued(calls: List<ClientScriptCall>): Unit = synchronized(monitor) { calls.forEach { waiting[it.id] = it } }

    /** The calls the client was sent and does not [have]: its copy of the step was lost. */
    fun undelivered(have: List<String>): List<ClientScriptCall> =
        synchronized(monitor) { waiting.values.filter { it.id !in have } }

    /** A lost poll can be repeated by the same mod. Another invocation has no copy of a completed
     * tool's answer, so giving it an outstanding call could repeat the action. Keep the original run
     * alive for its recipient to finish submitting results. The caller holds [observing]. */
    fun deliver(step: ClientScriptStep, delivery: String?): ClientScriptStep = synchronized(monitor) {
        if (step.calls.isEmpty()) return@synchronized step
        // A result can arrive beside the poll, even after undelivered() chose these calls.
        val outstanding = step.calls.filter { it.id in waiting }
        if (outstanding.isEmpty()) return@synchronized ClientScriptStep()
        if (recipient != null && recipient != delivery.orEmpty()) {
            val pending = outstanding.joinToString { "${it.name} (${it.id})" }
            return@synchronized ClientScriptStep(
                done = "Script delivery interrupted\nAn earlier client may already have run $pending. " +
                    "Its results can still arrive. Check the effects before requesting a new action.",
            )
        }
        recipient = delivery.orEmpty()
        step.copy(calls = outstanding)
    }

    /** Whether the call [answer] is for was still waiting; a result handed in twice reaches the script once. */
    fun answered(answer: ClientScriptValue): Boolean = synchronized(monitor) {
        if (waiting.remove(answer.value.id) == null) return@synchronized false
        if (waiting.isEmpty()) recipient = null
        media += answer.media
        loaded += answer.value.loaded.map { it.name }
        answers++
        true
    }

    /** Whether a call still runs, or one has answered since [count] had. */
    fun isBusySince(count: Int): Boolean = synchronized(monitor) { waiting.isNotEmpty() || answers != count }

    /** Starts an observation of the length the model asked for, or the default. */
    fun observeAgain(now: Long) {
        val options = checkNotNull(invocation) { "a run is read before it is observed" }.options
        val budget = options.unsignedYieldTimeMs?.min(LONGEST_YIELD_MS.toBigInteger())?.toLong()
            ?: options.yieldTimeMs.coerceAtMost(LONGEST_YIELD_MS)
        yieldsAtMs = now + budget
    }

    fun close() {
        cell?.engine?.close()
    }

    fun answerCount(): Int = synchronized(monitor) { answers }

    fun notified(text: String) {
        if (text.isNotBlank()) synchronized(monitor) { notified += history.text(text) }
    }

    fun keep(step: CodeModeStep.Yielded): Unit = yielded.append(step)

    fun whole(step: CodeModeStep): CodeModeStep = yielded.drainInto(step)

    fun output(output: JsonElement): ClientScriptOutput = synchronized(monitor) {
        ClientScriptOutput(output, notified.toList(), cell?.callId ?: call.callId, media.toList(), loaded.toList())
    }
}

// Keeps "now plus the budget" inside a Long for any budget the model writes.
private const val LONGEST_YIELD_MS = Long.MAX_VALUE / 4
