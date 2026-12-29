// NEW: advances one live JavaScript cell while exposing only ordinary client tool calls.
package splice.codemode.bridge

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.withContext
import splice.codemode.bridge.callbacks.CodeModeCallIssuanceGuard
import splice.codemode.bridge.callbacks.CodeModeCallIssuerEmitter
import splice.codemode.bridge.callbacks.CodeModeCallIssuerPoison
import splice.codemode.bridge.callbacks.CodeModeCallIssuerRetry
import splice.codemode.bridge.callbacks.CodexCodeModeCallIssuer
import splice.codemode.bridge.callbacks.CodexCodeModeCallIssuerActions
import splice.codemode.bridge.callbacks.CodexCodeModeIncrementalOutcomes
import splice.codemode.bridge.stream.CodeModeClientCalls
import splice.codemode.bridge.stream.CodeModeLiveRound
import splice.codemode.bridge.stream.CodeModeLocalOutcome
import splice.codemode.bridge.stream.CodeModeNativeObservation
import splice.codemode.bridge.stream.CodeModeNativeSteps
import splice.codemode.bridge.stream.CodeModeNativeWallTime
import splice.codemode.bridge.stream.CodeModeOversizedCalls
import splice.codemode.bridge.stream.CodeModeRecoveryHistory
import splice.codemode.bridge.stream.CodeModeRejection
import splice.codemode.bridge.stream.CodeModeRuntimeFailures
import splice.codemode.bridge.stream.CodeModeSourceInterruptedException
import splice.codemode.bridge.stream.CodeModeStreamingCell
import splice.core.turn.TurnOutcome
import splice.core.util.Cancellables
import splice.upstream.codemode.CodeModeCell
import splice.upstream.codemode.CodeModeResult
import splice.upstream.codemode.CodeModeStep
import splice.upstream.failure.CodeModeToolException
import splice.upstream.sse.WireSink
import java.io.IOException

/** One step of a running script: the results its calls returned, where the step writes, and the live round and
 *  recovery it came from, when it came from one. */
internal data class CodeModeAdvanceRequest(
    val record: CodeModeRecord,
    val turn: CodexCodeModeBridge.Turn,
    val disableParallel: Boolean,
    val results: List<CodeModeResult>,
    val sink: WireSink,
    val source: CodeModeLiveRound? = null,
    val recovery: CodeModeRecoveryHistory.Delivery? = null,
)

internal class CodexCodeModeMachine(
    private val config: CodeModeBridgeConfig,
    private val registry: CodexCodeModeRegistry,
    private val validation: CodexCodeModeValidation,
) {
    private val nativeSteps = CodeModeNativeSteps(registry, CodeModeNativeWallTime(::wallMillis))
    private val failures = CodeModeRuntimeFailures(registry)

    private val oversized = CodeModeOversizedCalls(config, validation)
    private val callIssuer = CodexCodeModeCallIssuer(
        config = config,
        registry = registry,
        validation = validation,
        oversized = oversized,
        actions = CodexCodeModeCallIssuerActions(
            guard = CodeModeCallIssuanceGuard { record, cell -> checkIssuable(record, cell) },
            emitter = CodeModeCallIssuerEmitter { record, calls, sink, cell, recovery ->
                emit(record, calls, sink, cell, recovery)
            },
            poison = CodeModeCallIssuerPoison { record, message -> poison(record, message) },
            retry = CodeModeCallIssuerRetry { request, cell, results ->
                dispatchStep(request, cell, cell.advance(results))
            },
        ),
    )

    suspend fun advance(request: CodeModeAdvanceRequest, extra: CodeModeExtra = CodeModeExtra.NONE): TurnOutcome {
        val record = request.record
        val source = request.source
        val now = config.clock.millis()
        registry.changes.edit(record) { it.stampCellStart(now) }
        return when {
            config.bounds.maxRounds?.let { record.progress.rounds >= it } == true ->
                poison(record, "code-mode round limit exceeded")
            else -> registry.retainedCells.acquire(record)?.let { cell ->
                try {
                    advanceCell(request, cell, extra)
                } finally {
                    registry.retainedCells.release(record)
                }
            }
                ?: when {
                    source?.sourceInterrupted == true -> {
                        record.live.cellStartedAt = null
                        source.outcome()
                    }
                    // The round closed this live cell and removed it before the step could take it.
                    source?.closedLiveCell == true ->
                        failures.ioFailure(record, CodeModeSourceInterruptedException(source.permanentEnding))
                    else -> poison(record, "code-mode cell is unavailable: ${lostMessage(record)}")
                }
        }
    }

    suspend fun emit(
        record: CodeModeRecord,
        calls: List<CodeModePending>,
        sink: WireSink,
        cell: CodeModeCell? = null,
        recovery: CodeModeRecoveryHistory.Delivery? = null,
    ): TurnOutcome {
        registry.changes.edit(record) { checkIssuable(it, cell) }
        val previous = record.issued.firstOrNull { it.requestDigest == record.progress.lastDigest }
        val served = previous?.calls ?: calls
        if (served.isEmpty()) {
            return CodeModeRejection.state("code-mode has no client calls to emit")
        }
        if (previous == null) {
            val streaming = cell as? CodeModeStreamingCell
            val sourceText = recovery?.text(streaming) ?: streaming?.deliveredText
            val observation = cell?.let(nativeSteps::observation)
            val receipts = record.deliveredOnly
            val progress = observation?.deliveredText(receipts).orEmpty()
            val text = (sourceText.orEmpty() + progress).takeIf(String::isNotEmpty) ?: sourceText
            val native = streaming?.deliveredNative
            val issued = CodeModeIssuedStep(record.progress.lastDigest, calls.map(CodeModePending::copy), text, native)
            // A failed save: the worker already advanced, but no callback reached the client. A retry
            // reuses persisted pending ids and earns this issuance with a successful save.
            registry.changes.save(
                record,
                undo = { it.update { copy(issued = this.issued - issued) } },
                growthBytes = calls.sumOf(splice.codemode.bridge.state.CodeModeWeight.STORED::call) +
                    splice.codemode.bridge.state.CodeModeWeight.STORED.delivered(issued),
            ) {
                checkIssuable(it, cell)
                it.update { copy(issued = this.issued + issued) }
            }
            observation?.delivered(receipts.size)
        }
        return replay(served, sink, cell)
    }

    /** Emit the prior recorded calls without touching the runtime's consumed cursor. */
    suspend fun replay(calls: List<CodeModePending>, sink: WireSink, cell: CodeModeCell? = null): TurnOutcome {
        CodeModeClientCalls.emit(calls, sink, cell)
        return CodeModeLocalOutcome.success(hasToolUse = true)
    }

    fun interrupt(record: CodeModeRecord, detail: String = "additional client content arrived"): TurnOutcome {
        val output = CodeModeExecOutput.terminated(record, detail, wallMillis(record), config.bounds.maxOutputChars)
        registry.complete(record, output)
        return CodeModeLocalOutcome.success()
    }

    /** The script's wall time so far; its stamp goes with it, since the record is terminal after this. */
    private fun wallMillis(record: CodeModeRecord): Long {
        val now = config.clock.millis()
        val began = record.live.cellStartedAt ?: now
        record.live.cellStartedAt = null
        return now - began
    }

    fun poison(record: CodeModeRecord, message: String): TurnOutcome.Failure = failures.poison(record, message)

    fun lostMessage(record: CodeModeRecord): String = failures.lostMessage(record)

    private suspend fun advanceCell(
        request: CodeModeAdvanceRequest,
        cell: CodeModeCell,
        extra: CodeModeExtra,
    ): TurnOutcome {
        val attempt = try {
            Cancellables.runCatchingBestEffort {
                registry.changes.edit(request.record) {
                    it.update { copy(progress = progress.copy(rounds = progress.rounds + 1)) }
                }
                if (request.results.isNotEmpty() && allPendingAnswered(request.record)) {
                    nativeSteps.observation(cell)?.resume(extra)
                }
                dispatchStep(request, cell, cell.advance(request.results))
            }
        } catch (error: CancellationException) {
            cancelled(request.record, cell, error)
            throw error
        }
        return attempt.getOrElse { failure ->
            if (failure is CodeModeToolException) {
                if (failure.preserveCell) nativeSteps.observation(cell)?.handOff()
                registry.complete(request.record, failure.diagnostic)
                CodeModeLocalOutcome.success()
            } else {
                failures.advanceFailure(request.record, failure)
            }
        }
    }

    private suspend fun cancelled(record: CodeModeRecord, cell: CodeModeCell, cancellation: CancellationException) {
        record.live.cellStartedAt = null
        val native = nativeSteps.observation(cell)
        if (native == null) {
            registry.lose(record, "code-mode cell cancelled: ${lostMessage(record)}", cancellation)
            return
        }
        withContext(NonCancellable) {
            try {
                native.yieldObservation()
            } catch (error: CancellationException) {
                // Keep the caller's original cancellation even if yielding itself was interrupted.
                failedYield(record, cancellation, error)
            } catch (error: IOException) {
                failedYield(record, cancellation, error)
            } catch (error: IllegalStateException) {
                failedYield(record, cancellation, error)
            } catch (error: IllegalArgumentException) {
                failedYield(record, cancellation, error)
            }
        }
    }

    private fun failedYield(record: CodeModeRecord, cancellation: CancellationException, error: Exception) {
        cancellation.addSuppressed(error)
        registry.lose(record, "code-mode observation could not be yielded", cancellation)
    }

    private suspend fun dispatchStep(
        request: CodeModeAdvanceRequest,
        cell: CodeModeCell,
        step: CodeModeStep,
    ): TurnOutcome {
        var observed = step
        while (observed is CodeModeStep.Notified) {
            nativeSteps.notify(request, cell, observed)
            observed = cell.advance()
        }
        return dispatchObserved(request, cell, observed).also { request.source?.billing?.prepare(it) }
    }

    private suspend fun dispatchObserved(
        request: CodeModeAdvanceRequest,
        cell: CodeModeCell,
        step: CodeModeStep,
    ): TurnOutcome = when (step) {
        is CodeModeStep.Calls -> callIssuer.accept(request, cell, step)
        is CodeModeStep.WaitingForResults ->
            CodexCodeModeIncrementalOutcomes.waitingForResults(registry, request.record, step)
        is CodeModeStep.Notified -> error("Native notification escaped its delivery loop")
        is CodeModeStep.Yielded -> nativeSteps.yielded(request, cell, step)
        is CodeModeStep.Completed -> complete(request.record, step, nativeSteps.observation(cell))
    }

    private fun allPendingAnswered(record: CodeModeRecord): Boolean =
        record.progress.pending.none { it.clientId !in record.results }

    private fun checkIssuable(record: CodeModeRecord, cell: CodeModeCell?) {
        val streaming = cell as? CodeModeStreamingCell ?: return
        streaming.checkSource()
        check(record.phase != CodeModePhase.LOST) { "code-mode source is lost; source was not rerun" }
    }

    private fun complete(
        record: CodeModeRecord,
        step: CodeModeStep.Completed,
        observation: CodeModeNativeObservation?,
    ): TurnOutcome {
        if (observation != null) return nativeSteps.output(record, step, observation)
        if (!validation.fitsOutput(step.output)) return poison(record, "code-mode output exceeds the size limit")
        val wall = wallMillis(record)
        val output = step.error?.let { CodeModeExecOutput.failed(step.output, it, wall, config.bounds.maxOutputChars) }
            ?: CodeModeExecOutput.completed(step.output, wall, config.bounds.maxOutputChars)
        registry.complete(record, output)
        return CodeModeLocalOutcome.success()
    }
}
