// NEW: v0.4.0 FEATURES.md §5 — the process seam `splice upgrade` runs the candidate jar,
// diff and systemctl through, and its JDK implementation. Split from UpgradeRelease.kt
// (concentration, 2026-09-13).
package splice.lifecycle.upgrade

import splice.core.util.SafeFailureText
import splice.lifecycle.process.ProcessOutcome
import splice.lifecycle.process.ProcessRequest
import splice.lifecycle.process.ProcessRunner
import splice.lifecycle.process.ProcessStderr
import splice.lifecycle.process.ProcessStdin
import splice.lifecycle.process.ProcessStdout

/** The exit a command that could not be started reports (the shell's 127). */
internal const val NO_SUCH_COMMAND = 127

/** The exit a command that ran past its deadline reports (timeout(1)'s 124). */
internal const val TIMED_OUT = 124
private const val MILLIS_PER_SECOND = 1_000L

/** Bounded process deadline so an upgrade subprocess (candidate preflight, diff, or systemctl) never hangs forever. */
private const val DEFAULT_TIMEOUT_MS = 300_000L

internal data class UpgradeExit(val code: Int, val stdout: String)

/** Run a command; [inherit] streams its output to the operator instead of capturing it, and gives it their input. */
internal fun interface UpgradeProcess {
    operator fun invoke(command: List<String>, inherit: Boolean): UpgradeExit
}

internal class JdkUpgradeProcess(
    private val timeoutMs: Long = DEFAULT_TIMEOUT_MS,
    private val runner: ProcessRunner = ProcessRunner(),
) : UpgradeProcess {
    override fun invoke(command: List<String>, inherit: Boolean): UpgradeExit {
        // The upgrade restarts the unit through `systemctl --user`, which needs the user manager's bus.
        // An inherited command may ask the person something (the release's fix session), so it reads their terminal too.
        val request = ProcessRequest(
            command = command,
            timeoutMs = timeoutMs,
            stdout = if (inherit) ProcessStdout.INHERIT else ProcessStdout.CAPTURE,
            stderr = ProcessStderr.INHERIT,
            stdin = if (inherit) ProcessStdin.INHERIT else ProcessStdin.DEFAULT,
            userManagerBus = true,
        )
        return when (val outcome = runner.run(request)) {
            is ProcessOutcome.Exited -> UpgradeExit(outcome.code, outcome.stdout)
            is ProcessOutcome.TimedOut ->
                UpgradeExit(TIMED_OUT, "${command.first()} did not finish within ${timeoutMs / MILLIS_PER_SECOND} s")
            is ProcessOutcome.Failed -> UpgradeExit(NO_SUCH_COMMAND, SafeFailureText.render(outcome.cause))
        }
    }
}
