package splice.codemode.bridge.stream

import splice.codemode.bridge.CodeModePersistenceException
import splice.codemode.bridge.CodeModeRecord
import splice.codemode.bridge.CodexCodeModeRegistry
import splice.codemode.bridge.state.CodeModeWorkerRecovery
import splice.core.failure.FailureCause
import splice.core.failure.FailureEvidence
import splice.core.failure.Moment
import splice.core.failure.Position
import splice.core.failure.ProtocolFault
import splice.core.failure.Tear
import splice.core.turn.TurnOutcome
import splice.core.turn.noRequestUsage
import splice.core.util.HandledFailures
import splice.core.util.SafeFailureText
import splice.upstream.failure.CodeModeInfrastructureException
import splice.upstream.failure.CodeModeTimeoutException
import splice.upstream.failure.CodeModeWorkerLostException
import java.io.IOException

/** Classifies runtime loss without exposing script bytes or rerunning accepted work. */
internal class CodeModeRuntimeFailures(private val registry: CodexCodeModeRegistry) {
    private val workerRecovery = CodeModeWorkerRecovery(registry)

    fun poison(record: CodeModeRecord, message: String): TurnOutcome.Failure {
        record.live.cellStartedAt = null
        registry.lose(record, message)
        return TurnOutcome.Failure(
            cause = FailureCause.Splice.Protocol(ProtocolFault.CODE_MODE_STATE),
            at = Position(Moment.MID_CONTENT, streamBegan = true),
            evidence = FailureEvidence(message),
            salvagedUsage = noRequestUsage,
        )
    }

    fun lostMessage(record: CodeModeRecord): String =
        "completed client call ids=${record.results.keys}; source was not rerun"

    fun ioFailure(record: CodeModeRecord, error: IOException): TurnOutcome.Failure = when (error) {
        is CodeModeTimeoutException -> poison(record, "code-mode runtime timed out; ${lostMessage(record)}")
        is CodeModeInfrastructureException -> poison(
            record,
            "code-mode infrastructure failure ${error.category}/${error.faultClass}; ${lostMessage(record)}",
        )
        is CodeModeSourceInterruptedException -> {
            record.live.cellStartedAt = null
            val message = "upstream code-mode source interrupted; ${lostMessage(record)}"
            registry.lose(record, message)
            error.verdict ?: TurnOutcome.Failure(
                cause = FailureCause.Path.Torn(Tear.RESET, toolOpen = false),
                at = Position(Moment.MID_CONTENT, streamBegan = true),
                evidence = FailureEvidence(message),
            )
        }
        is CodeModeWorkerLostException -> {
            record.live.cellStartedAt = null
            workerRecovery.lost(record)
        }
        else -> poison(record, runtimeFailure(error, record))
    }

    fun advanceFailure(record: CodeModeRecord, failure: Throwable): TurnOutcome.Failure = when {
        failure is CodeModePersistenceException -> throw failure
        failure is IOException -> ioFailure(record, failure)
        failure is IllegalStateException || failure is IllegalArgumentException ->
            poison(record, runtimeFailure(failure, record))
        failure is RuntimeException -> {
            HandledFailures.record("codex.code_mode_machine.runtime_failure", failure)
            poison(
                record,
                "code-mode runtime failed: RuntimeException: message withheld; " +
                    "accepted results=${record.results.size}; source was not rerun",
            )
        }
        else -> throw failure
    }

    /** Throwable messages may contain script or tool bytes. Only the known capacity message is public. */
    fun runtimeFailure(error: Throwable, record: CodeModeRecord): String {
        val firstLine = error.message?.lineSequence()?.firstOrNull()?.trim()
        val detail = if (firstLine == "worker pool exhausted") firstLine else "message withheld"
        return "code-mode runtime failed: ${error::class.simpleName}: $detail${SafeFailureText.site(error)}; " +
            "accepted results=${record.results.size}; source was not rerun"
    }
}
