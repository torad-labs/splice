// NEW: recovery menus, post-enable managed-policy/agy checks, and interactive hooks for `splice desktop on`.
package splice.app.cli.desktop

import splice.app.cli.hook.StreamTerminal
import splice.app.cli.setup.RecoveryOption
import splice.app.cli.setup.SetupAgyCheck
import splice.app.cli.setup.SetupCommand
import splice.app.cli.setup.SetupManagedPolicy
import splice.app.cli.setup.SetupRecovery
import splice.app.desktop.setup.SideBySideDesktop
import splice.core.terminal.TerminalOutput
import splice.core.util.EnvReader
import splice.lifecycle.seatd.SeatdCompanion

/** Launches isolated side-by-side Claude (Splice) when org MDM blocks full Desktop mode. */
internal fun interface SideBySideFallback {
    fun launch(): Int
}

/** Launches `splice setup` when no provider is configured yet. */
internal fun interface SetupFallback {
    suspend fun run(): Boolean
}

/** Recovery, managed-policy, and agy-readiness collaborators for `splice desktop on`. */
internal data class DesktopCommandHooks(
    val recovery: SetupRecovery,
    val managedPolicy: SetupManagedPolicy,
    val agyCheck: SetupAgyCheck,
    val sideBySide: SideBySideFallback,
    val setup: SetupFallback,
) {
    /** Prompts on a terminal after seatd is declined or fails to install: 0 retry, 1 continue, else cancel. */
    fun chooseCompanionRecovery(failedMessage: String?): Int? {
        val title = if (failedMessage != null) {
            "seatd install failed ($failedMessage). How would you like to proceed?"
        } else {
            "seatd was not installed. How would you like to proceed?"
        }
        return recovery.choose(title, SEATD_RECOVERY_OPTIONS, defaultIndex = 0)
    }

    /** Installs or merges the Code-tab wrapper and checks agy readiness right after Desktop is enabled. */
    suspend fun afterEnabled(allowSudo: Boolean = true) {
        managedPolicy.install(allowSudo = allowSudo)
        agyCheck.check()
    }

    /** Reverts Splice's managed wrapper right after Desktop is disabled; never blocks `desktop off`. */
    fun afterDisabled(allowSudo: Boolean) {
        managedPolicy.revert(allowSudo = allowSudo)
    }

    /** Maps a daemon refusal string to an interactive recovery menu instead of a dead-end exit. */
    suspend fun recoverRefusal(reason: String, out: TerminalOutput): Int = when {
        MDM_REFUSAL_MARKER in reason -> recoverMdmBlock(reason, out)
        NO_PROVIDER_MARKER in reason -> recoverNoProvider()
        else -> 1
    }

    private fun recoverMdmBlock(reason: String, out: TerminalOutput): Int {
        val picked = recovery.choose(
            "Organization managed configuration blocks full Claude Desktop mode. Choose how to continue:",
            MDM_RECOVERY_OPTIONS,
            defaultIndex = 0,
        )
        return when (picked) {
            0 -> sideBySide.launch()
            1 -> {
                out.line("Run: splice launch claude")
                0
            }
            2 -> {
                val blockingPath = reason.removePrefix("splice desktop: ").substringBefore(" exists:")
                out.line("Blocking managed configuration path: $blockingPath")
                1
            }
            else -> 1
        }
    }

    private suspend fun recoverNoProvider(): Int {
        val picked = recovery.choose(
            "No provider is configured in Splice yet. Choose how to continue:",
            NO_PROVIDER_RECOVERY_OPTIONS,
            defaultIndex = 0,
        )
        return if (picked == 0 && setup.run()) 0 else 1
    }
}

internal object DefaultDesktopHooks {
    fun create(
        env: EnvReader,
        out: TerminalOutput,
        err: TerminalOutput,
        stdin: StreamTerminal,
        seatd: SeatdCompanion,
    ): DesktopCommandHooks {
        val recovery = SetupRecovery(out, stdin)
        return DesktopCommandHooks(
            recovery = recovery,
            managedPolicy = SetupManagedPolicy(env, out, recovery),
            agyCheck = SetupAgyCheck(env, out, recovery, seatd = seatd),
            sideBySide = SideBySideFallback { SideBySideDesktop(env, out, err).launch(emptyList()) },
            setup = SetupFallback { SetupCommand(env = env).setup() },
        )
    }

    fun confirmAnswer(question: String): Boolean {
        val raw = System.console()?.readLine(question)?.trim()?.lowercase() ?: return false
        val defaultYes = "[Y/n]" in question
        return if (raw.isEmpty()) defaultYes else raw in setOf("y", "yes")
    }
}

private val SEATD_RECOVERY_OPTIONS = listOf(
    RecoveryOption("Retry"),
    RecoveryOption("Continue without seatd (no Gemini/live-switch)"),
    RecoveryOption("Cancel"),
)

private val MDM_RECOVERY_OPTIONS = listOf(
    RecoveryOption("Launch isolated side-by-side Claude (Splice)"),
    RecoveryOption("Use terminal splice launch claude"),
    RecoveryOption("Show blocking path"),
)

private val NO_PROVIDER_RECOVERY_OPTIONS = listOf(
    RecoveryOption("Connect a provider now (splice setup)"),
    RecoveryOption("Cancel"),
)

private const val MDM_REFUSAL_MARKER = "a managed configuration decides"
private const val NO_PROVIDER_MARKER = "no provider is in the door"
