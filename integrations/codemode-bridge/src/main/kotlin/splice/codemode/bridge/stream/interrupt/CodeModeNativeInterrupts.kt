package splice.codemode.bridge.stream.interrupt

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.supervisorScope
import splice.codemode.bridge.CodeModeInterruptedCell
import splice.codemode.bridge.stream.CodeModeHeldNativeCell
import splice.upstream.codemode.CodeModeStep
import java.io.IOException
import java.util.concurrent.ConcurrentHashMap

/** An interrupt snapshots existing engine owners; it never starts a runtime or closes a session. */
internal class CodeModeNativeInterrupts {
    private val active = ConcurrentHashMap<Pair<String, String>, CodeModeHeldNativeCell>()

    fun started(key: String, held: CodeModeHeldNativeCell) {
        active.putIfAbsent(key to held.cell.cellId, held)
    }

    fun holds(key: String, cell: splice.upstream.codemode.NativeCodeModeCell): Boolean =
        active[key to cell.cellId]?.cell === cell

    /** Public ids can be reused. An old observer must never release its replacement. */
    fun release(key: String, cell: splice.upstream.codemode.NativeCodeModeCell): Boolean {
        val id = key to cell.cellId
        val held = active[id] ?: return false
        return held.cell === cell && active.remove(id, held)
    }

    fun closeSession(key: String) {
        active.keys.removeIf { it.first == key }
    }

    fun close() {
        active.clear()
    }

    fun snapshot(key: String): List<CodeModeHeldNativeCell> =
        active.entries.filter { it.key.first == key }.map { it.value }

    suspend fun interrupt(selected: List<CodeModeHeldNativeCell>): List<CodeModeNativeInterruptedCell> =
        supervisorScope {
            selected.map { target -> async { terminate(target) } }.awaitAll()
        }

    private suspend fun terminate(owner: CodeModeHeldNativeCell): CodeModeNativeInterruptedCell = try {
        when (val step = owner.cell.terminate()) {
            is CodeModeStep.Completed -> CodeModeNativeInterruptedCell(
                owner,
                CodeModeInterruptedCell(owner.cell.cellId, step.terminated, step.error),
                step,
            )
            is CodeModeStep.Calls, is CodeModeStep.WaitingForResults, is CodeModeStep.Notified,
            is CodeModeStep.Yielded,
            -> failure(owner, "Native termination did not finish the cell")
        }
    } catch (cancelled: CancellationException) {
        throw cancelled
    } catch (error: IOException) {
        failed(owner, error)
    } catch (error: IllegalStateException) {
        failed(owner, error)
    } catch (error: IllegalArgumentException) {
        failed(owner, error)
    }

    private fun failed(owner: CodeModeHeldNativeCell, error: Exception): CodeModeNativeInterruptedCell =
        failure(owner, error.message ?: "Native termination failed")

    private fun failure(owner: CodeModeHeldNativeCell, message: String): CodeModeNativeInterruptedCell =
        CodeModeNativeInterruptedCell(
            owner,
            CodeModeInterruptedCell(owner.cell.cellId, false, message),
            ended = null,
        )
}

/** [ended] is the cell's last step, or null when the engine did not end it. */
internal data class CodeModeNativeInterruptedCell(
    val owner: CodeModeHeldNativeCell,
    val result: CodeModeInterruptedCell,
    val ended: CodeModeStep.Completed?,
)
