// NEW: cell disposal cancels its source reader; normal EOF preserves successful terminal usage.
package splice.codemode.bridge.stream

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import splice.codemode.bridge.CodeModePersistenceException
import splice.codemode.bridge.CodeModePhase
import splice.codemode.bridge.CodeModeRecord
import splice.codemode.bridge.stream.early.CodeModeEarlyEnd
import splice.upstream.codemode.CodeModeCell
import splice.upstream.codemode.CodeModeResult
import splice.upstream.codemode.CodeModeStep
import splice.upstream.failure.CodeModeInfrastructureException
import java.io.IOException

internal class CodeModeStreamingCell(
    private val cell: CodeModeCell,
    private val record: CodeModeRecord,
    private val round: CodeModeLiveRound,
) : CodeModeCell by cell {
    val nativeObservation: CodeModeNativeObservation? get() = cell as? CodeModeNativeObservation

    var deliveredText: String? = null
        private set
    val deliveredNative: List<kotlinx.serialization.json.JsonElement>?
        get() = round.deliveredNative(record) ?: round.switching.deliveredNative

    override suspend fun advance(results: List<CodeModeResult>): CodeModeStep {
        currentCoroutineContext().ensureActive()
        checkSource()
        return try {
            val step = cell.advance(results)
            checkSource()
            if (step is CodeModeStep.Calls) {
                // The first of these calls may take over the round's early Write block (CodeModeEarlyBlocks).
                deliveredText = round.switching.detach(CodeModeEarlyEnd.KEEP)
                round.lifecycle.delivered(round.switching.deliveredText)
            }
            step
        } catch (error: CancellationException) {
            throw error
        } catch (error: CodeModeInfrastructureException) {
            throw error
        } catch (error: CodeModePersistenceException) {
            throw error
        } catch (error: IOException) {
            checkClosed()
            throw error
        } catch (error: IllegalStateException) {
            checkClosed()
            throw error
        }
    }

    /** Also checked under the registry key immediately before calls are saved or issued. A step holding this cell when
     *  the round lost its source ends as a torn source's step does. */
    fun checkSource() {
        if (round.sourceInterrupted || round.sourceLost) {
            throw CodeModeSourceInterruptedException(round.permanentEnding)
        }
    }

    /** After the cell threw: a cell the round closed under this step, a dead reader's included, ends the step as a
     *  torn source's step, never as splice's protocol failure. A dead reader alone does not stop a step that has not
     *  met the closed cell, so a result already delivered before the loss still reaches the script. */
    private fun checkClosed() {
        if (round.sourceInterrupted || round.closedLiveCell) {
            throw CodeModeSourceInterruptedException(round.permanentEnding)
        }
    }

    /** A round its lease let go ([CodeModeCutClaim.released]) runs on to its terminal, which bills the row it is owed:
     *  closing its cell frees only the engine. A close that fails still cancels a reader nothing else would. */
    override fun close() {
        try {
            cell.close()
        } finally {
            val settled = record.phase == CodeModePhase.COMPLETED || record.sourceState?.complete == true
            if (!settled && !round.cut.released) round.cancel()
        }
    }
}
