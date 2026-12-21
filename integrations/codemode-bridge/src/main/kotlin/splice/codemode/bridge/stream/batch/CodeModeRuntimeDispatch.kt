package splice.codemode.bridge.stream.batch

import kotlinx.coroutines.withContext
import splice.codemode.bridge.CodeModeAdvanceRequest
import splice.codemode.bridge.CodeModeRecord
import splice.codemode.bridge.CodeModeRunContext
import splice.codemode.bridge.CodexCodeModeMachine
import splice.codemode.bridge.CodexCodeModeRegistry
import splice.codemode.bridge.history.CodeModeUpstreamHistory
import splice.codemode.bridge.stream.CodeModeLiveRound
import splice.codemode.bridge.stream.CodeModeRuntimeSelection
import splice.codemode.bridge.stream.CodeModeRuntimeStarter
import splice.codemode.bridge.stream.CodeModeStreams
import splice.core.failure.FailureCause
import splice.core.failure.FailureEvidence
import splice.core.failure.Moment
import splice.core.failure.Position
import splice.core.turn.TurnOutcome
import splice.core.turn.noRequestUsage
import splice.upstream.codemode.CodeModePerfContext

/** Dispatch proof, runtime adoption and the first foreground observation share one selected item identity. */
internal class CodeModeRuntimeDispatch(
    private val starter: CodeModeRuntimeStarter,
    private val registry: CodexCodeModeRegistry,
    private val machine: CodexCodeModeMachine,
    private val streams: CodeModeStreams,
    private val sent: CodeModeUpstreamHistory,
    private val batches: CodeModeBatchDispatch,
) {
    suspend fun selected(
        record: CodeModeRecord,
        selected: CodeModeRuntimeSelection,
        context: CodeModeRunContext,
        stream: CodeModeLiveRound?,
        restarting: CodeModeBatchStart,
    ): Pair<CodeModeRecord, TurnOutcome> = if (selected.record.id != record.id) {
        val round = checkNotNull(stream)
        streams.keep(selected.record, round, record)
        restarting.start(selected.record, context, round)
    } else {
        when (selected) {
            is CodeModeRuntimeSelection.Refused -> record to starter.refused(record, selected.reason)
            is CodeModeRuntimeSelection.Ready -> start(record, context, stream)
        }
    }

    suspend fun start(
        record: CodeModeRecord,
        context: CodeModeRunContext,
        stream: CodeModeLiveRound?,
    ): Pair<CodeModeRecord, TurnOutcome> {
        if (!batches.start(record, sent.clientStart(context))) return record to failure(record, stream)
        val cell = starter.start(record, context, stream)
        val outcome = if (!registry.attach(record, cell)) {
            failure(record, stream)
        } else {
            withContext(
                CodeModePerfContext(
                    context.link.post.perf?.observations,
                    context.link.post.perf?.upstream?.observations?.links,
                ),
            ) {
                machine.advance(
                    CodeModeAdvanceRequest(
                        record,
                        context.turn,
                        context.disableParallel,
                        emptyList(),
                        streams.attach(record, context.link.sink),
                        stream,
                        context.recovery?.delivery(record),
                    ),
                )
            }
        }
        return record to outcome
    }

    private suspend fun failure(record: CodeModeRecord, stream: CodeModeLiveRound?): TurnOutcome =
        stream?.failureOutcome(record) ?: TurnOutcome.Failure(
            cause = FailureCause.Splice.Internal(),
            at = Position(Moment.MID_CONTENT, streamBegan = true),
            evidence = FailureEvidence(record.error.orEmpty()),
            salvagedUsage = noRequestUsage,
        )
}
