package splice.codemode.bridge.stream

import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.jsonObject
import splice.codemode.bridge.CodeModeExtra
import splice.codemode.bridge.CodeModeToolPolicy
import splice.codemode.bridge.stream.interrupt.CodeModeNativeInterrupts
import splice.codemode.bridge.stream.session.CodeModeNativeServices
import splice.core.util.JsonScalars
import splice.upstream.codemode.CodeModeCell
import splice.upstream.codemode.CodeModeInvocationAction
import splice.upstream.codemode.CodeModeResult
import splice.upstream.codemode.CodeModeStep
import splice.upstream.codemode.NATIVE_POST_CALLBACK_MIN_OBSERVE_MS
import splice.upstream.codemode.NativeCodeModeCell
import splice.upstream.codemode.NativeYieldBuffer
import java.math.BigInteger
import java.util.concurrent.ConcurrentHashMap

/** Live engines remain session-local. Durable ids describe lost engines after restart; they never replay source. */
internal class CodeModeNativeCells : AutoCloseable {
    val services = CodeModeNativeServices()
    private val ownership = services.monitor
    private val cells = ConcurrentHashMap<Pair<String, String>, CodeModeHeldNativeCell>()
    private val completed = ConcurrentHashMap<Pair<String, String>, String>()

    /** Every cell this process handed to the pool since its session opened, including one a wait now observes. */
    private val owned = ConcurrentHashMap.newKeySet<Pair<String, String>>()
    val interrupts = CodeModeNativeInterrupts()

    suspend fun interrupt(key: String, clientSessionId: String): splice.codemode.bridge.CodeModeInterruptOutcome {
        val selected = synchronized(ownership) {
            if (services.owns(key, clientSessionId)) interrupts.snapshot(key) else null
        } ?: return splice.codemode.bridge.CodeModeInterruptOutcome.Unavailable
        val cells = interrupts.interrupt(selected).mapNotNull { interrupted ->
            val held = interrupted.owner
            // A late receipt for an old engine cannot retire the new engine's records either.
            if (interrupted.ended != null && !completed(key, held.cell, held.notificationCallId)) {
                null
            } else {
                interrupted.result
            }
        }
        return splice.codemode.bridge.CodeModeInterruptOutcome.Interrupted(cells)
    }

    /** Keeps a yielded cell for a later wait. False when an interrupt or its session's close ended it since it yielded:
     *  nothing is left to keep, and its caller closes it. */
    fun retain(key: String, cell: NativeCodeModeCell, notificationCallId: String): Boolean = synchronized(ownership) {
        val id = key to cell.cellId
        if (!interrupts.holds(key, cell)) {
            if (completed.containsKey(id)) owned += id
            return@synchronized false
        }
        val previous = cells.putIfAbsent(id, CodeModeHeldNativeCell(cell, notificationCallId))
        check(previous == null || previous.cell === cell) { "Native cell identity is already owned" }
        completed.remove(id)
        owned += id
        true
    }

    /** Whether this process ever held [id]'s engine; a durable running id it never held was lost with its process. */
    fun owns(key: String, id: String): Boolean = (key to id) in owned

    fun takeRetained(key: String, id: String): CodeModeHeldNativeCell? = cells.remove(key to id)

    fun missing(key: String, id: String, notificationCallId: String? = null): CodeModeHeldNativeCell =
        CodeModeHeldNativeCell(
            CodeModeMissingNativeCell(id),
            notificationCallId ?: completed[key to id].orEmpty(),
        )

    /** Only a live owner may retire a cell. Journal entries and stale controls have no such capability. */
    fun completed(key: String, cell: NativeCodeModeCell, notificationCallId: String): Boolean =
        synchronized(ownership) {
            if (!interrupts.release(key, cell)) return@synchronized false
            val id = key to cell.cellId
            completed[id] = notificationCallId
            cells[id]?.takeIf { it.cell === cell }?.let { cells.remove(id, it) }
            true
        }

    fun closeSession(recordKey: String) = synchronized(ownership) {
        val key = services.nativeSession(recordKey)
        interrupts.closeSession(key)
        val ended = cells.entries.filter { it.key.first == key }
        ended.forEach { (id, held) -> if (cells.remove(id, held)) held.cell.close() }
        completed.keys.removeIf { it.first == key }
        owned.removeIf { it.first == key }
        services.closeSession(key)
    }

    override fun close() = synchronized(ownership) {
        interrupts.close()
        val ending = cells.values.toList()
        cells.clear()
        completed.clear()
        owned.clear()
        services.clear()
        ending.forEach { it.cell.close() }
    }
}

/** Foreground records may close after a yield. Only an explicit handoff transfers engine ownership to the pool. */
internal class CodeModeNativeObservation(
    private val key: String,
    private val cell: NativeCodeModeCell,
    val invocation: CodeModeNativeInvocation,
    private val retained: CodeModeNativeCells,
    val notificationCallId: String,
    val toolPolicy: CodeModeToolPolicy = CodeModeToolPolicy(),
) : CodeModeCell {
    private var handedOff = false
    private var initial = true
    private var deferred: CodeModeStep.Yielded? = null
    private val bufferedYield = NativeYieldBuffer()
    private var reobservingDeferred = false
    private var steering = false
    private var deliveredCount = 0
    val cellId: String get() = cell.cellId

    override suspend fun <T> withInvocationContext(id: String, action: CodeModeInvocationAction<T>): T =
        cell.withInvocationContext(id, action)

    override suspend fun advance(results: List<CodeModeResult>): CodeModeStep {
        cell.submitResults(results)
        if (initial && invocation.terminate) {
            initial = false
            return observed(cell.terminate())
        }
        initial = false
        val queued = deferred
        deferred = null
        if (steering) {
            steering = false
            if (queued == null) cell.yieldObservation()
        }
        val step = queued ?: observeCell()
        return observed(step)
    }

    private suspend fun observeCell(): CodeModeStep {
        val reobserving = reobservingDeferred
        reobservingDeferred = false
        val unsigned = invocation.options.unsignedYieldTimeMs
        return if (unsigned != null) {
            val budget = if (reobserving) {
                unsigned.max(BigInteger.valueOf(NATIVE_POST_CALLBACK_MIN_OBSERVE_MS))
            } else {
                unsigned
            }
            cell.observe(budget)
        } else {
            val budget = if (reobserving) {
                maxOf(invocation.options.yieldTimeMs, NATIVE_POST_CALLBACK_MIN_OBSERVE_MS)
            } else {
                invocation.options.yieldTimeMs
            }
            cell.observe(budget)
        }
    }

    private fun observed(step: CodeModeStep): CodeModeStep {
        val merged = bufferedYield.drainInto(step)
        if (merged is CodeModeStep.Completed) retained.completed(key, cell, notificationCallId)
        return merged
    }

    /** Both notify delivery paths append to the record, even when progress arrives before this observation exists. */
    fun deliveredText(receipts: List<JsonElement>): String = buildString {
        for (index in deliveredCount until receipts.size) {
            append(checkNotNull(JsonScalars.str(receipts[index].jsonObject, "content")))
        }
    }

    fun delivered(count: Int) {
        deliveredCount = count
    }

    fun defer(step: CodeModeStep.Yielded) {
        check(deferred == null) { "Native foreground observation was already deferred" }
        deferred = step
    }

    /** Codex steers the observation, not the script. Submit results first, then take the host's
     *  completion or yield. An existing deferred yield already gives the prompt its turn. */
    fun resume(extra: CodeModeExtra) {
        steering = extra == CodeModeExtra.STEERING
        if (steering) return
        val stale = deferred ?: return
        deferred = null
        bufferedYield.append(stale)
        reobservingDeferred = true
    }

    fun handOff() {
        handedOff = retained.retain(key, cell, notificationCallId)
    }

    /** Foreground preemption closes its observation, while this retained owner keeps the same native cell. */
    suspend fun yieldObservation() {
        cell.yieldObservation()
    }

    override fun close() {
        if (!handedOff) {
            retained.interrupts.release(key, cell)
            cell.close()
        }
    }
}

internal data class CodeModeHeldNativeCell(val cell: NativeCodeModeCell, val notificationCallId: String)

/** Runtime service::missing_cell_response applies equally to unknown, exhausted and wrong-session ids. */
private class CodeModeMissingNativeCell(override val cellId: String) : NativeCodeModeCell {
    override suspend fun submitResults(results: List<CodeModeResult>) {
        require(results.isEmpty()) { "A completed native cell owns no pending callback" }
    }
    override suspend fun advance(results: List<CodeModeResult>): CodeModeStep {
        submitResults(results)
        return missing()
    }
    override suspend fun observe(yieldTimeMs: Long): CodeModeStep = missing()
    override suspend fun observe(yieldTimeMs: BigInteger): CodeModeStep = missing()
    override suspend fun terminate(): CodeModeStep = missing()
    override fun close() = Unit

    private fun missing(): CodeModeStep = CodeModeStep.Completed("", error = "exec cell $cellId not found")
}
