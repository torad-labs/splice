// NEW: interactive pre-launch seatd prompt, daemon/binary recovery menus, and managed-policy offer for side-by-side.
package splice.setup.beside

import splice.core.terminal.TerminalOutput
import splice.core.util.EnvReader
import splice.desktop.seatd.SeatdAdvice
import splice.desktop.seatd.SeatdChoice
import splice.desktop.seatd.SeatdConsent
import splice.lifecycle.seatd.SeatdCompanion
import splice.lifecycle.seatd.SeatdInstaller
import splice.sessions.command.hook.StreamDevice
import splice.sessions.command.hook.StreamTerminal
import splice.setup.DaemonUp
import splice.setup.wizard.RecoveryOption
import splice.setup.wizard.SetupManagedPolicy
import splice.setup.wizard.SetupRecovery
import splice.storage.process.ProcessContext
import splice.storage.process.ProcessRunner
import java.nio.file.Path

/** Fallback action when the user chooses to open terminal `splice launch claude` instead of Desktop. */
internal fun interface TerminalClaudeFallback {
    public fun launch(): Int
}

/** Interactive terminal seams and recovery flows for side-by-side Desktop launches. */
internal data class SideBySideUi(
    public val stdin: StreamTerminal,
    public val recovery: SetupRecovery,
    public val managedPolicy: SetupManagedPolicy,
    public val terminalFallback: TerminalClaudeFallback,
    public val seatd: SeatdCompanion,
) {
    /** A missing runtime must never silently change the launch path. */
    public fun ensureSeatdBeforeLaunch(env: EnvReader, out: TerminalOutput): Boolean {
        if (seatd.ready()) return true
        if (!stdin.isTerminal()) {
            out.line("splice: seatd is required. " + SeatdAdvice.how)
            return false
        }
        val picked = recovery.choose("Splice requires seatd.", SIDE_BY_SIDE_SEATD_OPTIONS)
        return picked == 0 && installSeatdWithRecovery(env, out)
    }

    /** Ensures the daemon is running on [port], offering retry or terminal fallback instead of a dead-end exit. */
    public fun ensureDaemonReady(port: Int, daemon: DaemonUp, out: TerminalOutput, err: TerminalOutput): Int? {
        while (!daemon.ensure(port)) {
            err.line("splice: the daemon is not running and could not be started on port $port")
            val picked = recovery.choose(
                "Splice daemon is not running on port $port. Choose how to continue:",
                DAEMON_RECOVERY_OPTIONS,
                defaultIndex = 0,
            )
            when (picked) {
                0 -> continue
                1 -> return terminalFallback.launch()
                else -> {
                    out.line("Next steps: run `splice doctor` to diagnose the daemon, or `splice launch claude`.")
                    return 1
                }
            }
        }
        return null
    }

    /** Offers retry, terminal fallback, or structured next steps when the Desktop binary is missing. */
    public fun recoverMissingBinary(out: TerminalOutput): Int? {
        val picked = recovery.choose(
            "Claude Desktop executable was not found. Choose how to continue:",
            DESKTOP_MISSING_RECOVERY_OPTIONS,
            defaultIndex = 0,
        )
        return when (picked) {
            0 -> {
                out.line("Tip: run `splice doctor` to inspect detected paths; re-checking now.")
                if (stdin.isTerminal()) null else 1
            }
            1 -> terminalFallback.launch()
            else -> {
                out.line("Next steps: install Claude Desktop, run `splice doctor`, or `splice launch claude`.")
                1
            }
        }
    }

    /** Installs or merges the Code-tab wrapper automatically right before launching Desktop. */
    public fun ensureManagedPolicy(launch: Path) {
        managedPolicy.install(launch, allowSudo = stdin.isTerminal())
    }

    private fun installSeatdWithRecovery(env: EnvReader, out: TerminalOutput): Boolean {
        SeatdConsent(env).save(SeatdChoice.OPTED_IN)?.let(out::line)
        while (true) {
            val result = seatd.install(SeatdAdvice.SETUP)
            SeatdAdvice.lines(result).forEach(out::line)
            if (result !is SeatdInstaller.Result.Failed) return true
            val next = recovery.choose(
                "seatd install failed. How would you like to proceed?",
                SIDE_BY_SIDE_SEATD_RETRY_OPTIONS,
                defaultIndex = 0,
            )
            when (next) {
                0 -> continue
                else -> return false
            }
        }
    }
}

internal object DefaultSideBySideUi {
    public fun create(env: EnvReader, out: TerminalOutput): SideBySideUi {
        val stdin = StreamDevice()
        val recovery = SetupRecovery(out, stdin)
        return SideBySideUi(
            stdin = stdin,
            recovery = recovery,
            managedPolicy = SetupManagedPolicy(env, out, recovery),
            terminalFallback = TerminalClaudeFallback {
                out.line("Run: splice launch claude")
                0
            },
            seatd = SeatdInstaller(env),
        )
    }

    public fun startProcess(command: List<String>, env: Map<String, String>): Int {
        ProcessRunner().interactive(command, ProcessContext(environment = env)).start()
        return 0
    }
}

private const val OPTION_CANCEL = "Cancel"

private val SIDE_BY_SIDE_SEATD_OPTIONS = listOf(
    RecoveryOption("Install seatd now"),
    RecoveryOption(OPTION_CANCEL),
)

private val SIDE_BY_SIDE_SEATD_RETRY_OPTIONS = listOf(
    RecoveryOption("Retry download"),
    RecoveryOption(OPTION_CANCEL),
)

private val DAEMON_RECOVERY_OPTIONS = listOf(
    RecoveryOption("Retry starting daemon / inspect doctor"),
    RecoveryOption("Launch terminal claude instead"),
    RecoveryOption(OPTION_CANCEL),
)

private val DESKTOP_MISSING_RECOVERY_OPTIONS = listOf(
    RecoveryOption("Retry / inspect doctor"),
    RecoveryOption("Launch terminal claude instead"),
    RecoveryOption(OPTION_CANCEL),
)
