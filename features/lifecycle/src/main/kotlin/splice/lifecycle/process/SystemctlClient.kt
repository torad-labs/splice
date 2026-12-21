// NEW: shared `systemctl --user` client backed by ProcessRunner (Wave 6-A), unifying status and text
// probes across SupervisedStart, UnitActiveState, and SpliceUnits.
package splice.lifecycle.process

import splice.core.util.HandledFailures
import splice.storage.process.ProcessOutcome
import splice.storage.process.ProcessRequest
import splice.storage.process.ProcessRunner
import splice.storage.process.ProcessStderr
import splice.storage.process.ProcessStdout

internal class SystemctlClient(
    private val runner: ProcessRunner = ProcessRunner(),
    private val command: List<String> = listOf("systemctl", "--user"),
) {
    /** Run `systemctl --user <args>` discarding stdout/stderr; returns exit code, [timedOutCode], or [absentCode]. */
    fun status(
        args: List<String>,
        timeoutMs: Long,
        failureTag: String,
        timedOutCode: Int,
        absentCode: Int,
    ): Int = when (
        val outcome = runner.run(
            ProcessRequest(
                command = command + args,
                timeoutMs = timeoutMs,
                stdout = ProcessStdout.DISCARD,
                stderr = ProcessStderr.DISCARD,
                userManagerBus = true,
            ),
        )
    ) {
        is ProcessOutcome.Exited -> outcome.code
        is ProcessOutcome.TimedOut -> timedOutCode
        is ProcessOutcome.Failed -> {
            HandledFailures.record(failureTag, outcome.cause)
            absentCode
        }
    }

    /** Run `systemctl --user <args>` capturing stdout and discarding stderr; returns stdout on exit 0, else null. */
    fun output(args: List<String>, timeoutMs: Long, failureTag: String): String? = when (
        val outcome = runner.run(
            ProcessRequest(
                command = command + args,
                timeoutMs = timeoutMs,
                stdout = ProcessStdout.CAPTURE,
                stderr = ProcessStderr.DISCARD,
                userManagerBus = true,
            ),
        )
    ) {
        is ProcessOutcome.Exited -> outcome.stdout.takeIf { outcome.code == 0 }
        is ProcessOutcome.TimedOut -> {
            outcome.cause?.let { HandledFailures.record("${failureTag}_timeout", it) }
            null
        }
        is ProcessOutcome.Failed -> {
            HandledFailures.record(failureTag, outcome.cause)
            null
        }
    }
}
