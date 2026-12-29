// NEW: only a typed failed boot permits reopening a fresh source cursor from its durable beginning.
package splice.codemode.bridge.stream

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.withContext
import splice.codemode.bridge.CODE_MODE_WAIT_TOOL_NAME
import splice.codemode.bridge.CodeModeBridgeConfig
import splice.codemode.bridge.CodeModePhase
import splice.codemode.bridge.CodeModeRecord
import splice.codemode.bridge.CodeModeRunContext
import splice.codemode.bridge.CodeModeToolPolicy
import splice.codemode.bridge.CodexCodeModeMachine
import splice.codemode.bridge.CodexCodeModeRegistry
import splice.codemode.bridge.state.diagnostics.CODE_MODE_RECORD_LOG_CHARS
import splice.codemode.bridge.stream.native.CodeModeNativeStartup
import splice.core.failure.FailureCause
import splice.core.failure.FailureEvidence
import splice.core.failure.Moment
import splice.core.failure.Position
import splice.core.perf.PerfKeys
import splice.core.turn.TurnOutcome
import splice.core.turn.noRequestUsage
import splice.core.util.Cancellables
import splice.core.util.SafeFailureText
import splice.upstream.codemode.CodeModeCell
import splice.upstream.codemode.CodeModePerfContext
import splice.upstream.codemode.CodeModeRuntime
import splice.upstream.codemode.NativeCodeModeLifecycle
import splice.upstream.codemode.availability.CodeModeAvailabilityPlan
import splice.upstream.failure.CodeModeCapacityException
import splice.upstream.failure.CodeModeInfrastructureException
import splice.upstream.failure.CodeModeStartException
import splice.upstream.failure.CodeModeToolException
import java.io.IOException

internal class CodeModeRuntimeStarter(
    private val run: CodeModeRuntimeRun,
    private val registry: CodexCodeModeRegistry,
    private val config: CodeModeBridgeConfig,
) {
    private val native = CodeModeNativeStartup(registry)

    suspend fun start(record: CodeModeRecord, context: CodeModeRunContext, stream: CodeModeLiveRound?): CodeModeCell =
        withContext(
            CodeModePerfContext(
                context.link.post.perf?.observations,
                context.link.post.perf?.upstream?.observations?.links,
            ),
        ) {
            try {
                record.live.runtimeDispatching = true
                if (stream == null) {
                    starting(record, context, null)
                } else {
                    stream.executing(record)
                    val cell = stream.sourceFor(record).whileStarting { starting(record, context, stream) }
                    CodeModeStreamingCell(cell, record, stream)
                }
            } catch (error: IOException) {
                reportSourceRejection(context, stream)
                throw error
            }
        }

    private fun reportSourceRejection(context: CodeModeRunContext, stream: CodeModeLiveRound?) {
        if (stream?.source?.startupRejected != true) return
        context.link.post.perf?.add(PerfKeys.CODE_MODE_START_REJECTED, 1)
        config.log("[code-mode] failed source released runtime startup; no cell adopted or source rerun")
    }

    private suspend fun starting(
        record: CodeModeRecord,
        context: CodeModeRunContext,
        stream: CodeModeLiveRound?,
    ): CodeModeCell {
        while (true) {
            try {
                return open(record, context, stream)
            } catch (error: CodeModeCapacityException) {
                // Nothing was dispatched. A parked callback, then an unread script of a client that runs its own,
                // yields before the script is refused. A pool holding only executing or borrowed cells and this
                // path's yielded engines refuses, and so does one whose choice of victim keeps moving to another key
                // past the registry's bounded rechecks.
                if (!registry.freeSlot(error.message.orEmpty())) {
                    registry.retainedCells.logRefusal()
                    throw error
                }
            }
        }
    }

    private suspend fun open(
        record: CodeModeRecord,
        context: CodeModeRunContext,
        stream: CodeModeLiveRound?,
    ): CodeModeCell {
        val host = runtime()
        if (host is NativeCodeModeLifecycle) return native.start(host, record, context, stream)
        check(record.origin.outer["name"]?.let { splice.core.util.JsonScalars.str(it) } != CODE_MODE_WAIT_TOOL_NAME) {
            "wait requires a native code-mode host"
        }
        return if (stream == null) {
            host.startSession(record.key, record.origin.source, context.turn.tools, context.turn.descriptions)
        } else {
            host.startStreamingSession(
                record.key,
                stream.sourceFor(record).view(),
                context.turn.tools,
                context.turn.descriptions,
            )
        }
    }

    suspend fun select(
        record: CodeModeRecord,
        stream: CodeModeLiveRound?,
        policy: CodeModeToolPolicy = CodeModeToolPolicy(),
    ): CodeModeRuntimeSelection {
        val unavailable =
            CodeModeAvailabilityPlan(config.runtimes.availability(), policy.presentation.toolMode).rejection
        // A script can run while its source still streams; a refusal and a native cell need the whole call.
        val whole = unavailable != null || CodeModeOuterCall(record.origin.outer).unsupported() != null ||
            (stream != null && runtime() is NativeCodeModeLifecycle)
        val selected = if (stream == null || !whole) {
            record
        } else {
            stream.select(record) ?: throw IOException("Native source did not complete")
        }
        val refusal = CodeModeOuterCall(selected.origin.outer).unsupported() ?: unavailable
        return if (refusal == null) {
            CodeModeRuntimeSelection.Ready(selected)
        } else {
            CodeModeRuntimeSelection.Refused(selected, refusal)
        }
    }

    fun refused(record: CodeModeRecord, reason: String): TurnOutcome.Success {
        registry.complete(record, reason)
        return CodeModeLocalOutcome.success()
    }

    /** A failure before source dispatch has a typed proof; every other start failure stays no-rerun. A throwable's
     *  message may contain script or tool bytes, so the log names each cause's kind and where it was thrown. */
    fun failed(record: CodeModeRecord, error: Exception?): TurnOutcome.Failure {
        val chain = generateSequence<Throwable>(error) { it.cause }.take(START_FAILURE_CAUSES)
            .joinToString(": ", transform = ::kind)
            .ifEmpty { "runtime exception" }
        config.log("[code-mode] ${record.id.take(CODE_MODE_RECORD_LOG_CHARS)}: runtime failed to start: $chain")
        val detail = if (error is CodeModeStartException) {
            registry.startup.failed(record)
            "code-mode runtime failed to start; its unstarted source is retained for retry"
        } else {
            val interrupted = "code-mode runtime start was interrupted; source was not rerun"
            registry.lose(record, interrupted)
            interrupted
        }
        return TurnOutcome.Failure(
            cause = FailureCause.Splice.Internal(),
            at = Position(Moment.MID_CONTENT, streamBegan = true),
            evidence = FailureEvidence(detail),
            salvagedUsage = noRequestUsage,
        )
    }

    private fun kind(cause: Throwable): String {
        val fault = if (cause is CodeModeInfrastructureException) " ${cause.category}/${cause.faultClass}" else ""
        return "${cause::class.simpleName}$fault${SafeFailureText.site(cause)}"
    }

    /** Cancellation after native adoption preserves the cell; earlier admission retains why it could not start. */
    fun cancelled(record: CodeModeRecord, error: CancellationException) {
        // LOST without an error is admission's no-rerun proof until the cell attaches.
        val admitted = record.phase == CodeModePhase.LOST && record.error == null
        if (record.phase != CodeModePhase.ACTIVE && !admitted) return
        if (record.live.nativeRuntime && registry.cell(record) != null) return
        registry.lose(record, "code-mode runtime start cancelled; source was not rerun", error)
    }

    /** Source and tool failures keep their established outcome before the generic startup policy is applied. */
    suspend fun failed(record: CodeModeRecord, stream: CodeModeLiveRound?, error: IOException): TurnOutcome = when {
        error is CodeModeToolException -> {
            registry.complete(record, error.diagnostic)
            CodeModeLocalOutcome.success()
        }
        else -> stream?.failureOutcome(record) ?: failed(record, error)
    }

    fun capacity(record: CodeModeRecord, error: CodeModeCapacityException, machine: CodexCodeModeMachine): TurnOutcome {
        val detail = "$CAPACITY_DETAIL: ${error.message}"
        config.log(
            "[code-mode] ${record.id.take(CODE_MODE_RECORD_LOG_CHARS)} (outer ${record.origin.outerCallId}): $detail",
        )
        return machine.interrupt(record, detail)
    }

    private fun runtime(): CodeModeRuntime = Cancellables.runCatchingBestEffort {
        run.runtime()
    }.getOrElse { failure ->
        when (failure) {
            is IOException -> throw CodeModeStartException(failure)
            is RuntimeException ->
                throw CodeModeStartException(IllegalStateException("code-mode host could not be opened", failure))
            else -> throw failure
        }
    }
}

/** How many causes of a failed start the log names; a chain may be long, or name itself. */
private const val START_FAILURE_CAUSES: Int = 4

private const val CAPACITY_DETAIL: String =
    "code-mode worker capacity reached; this script did not start. Retry when a slot is free"
