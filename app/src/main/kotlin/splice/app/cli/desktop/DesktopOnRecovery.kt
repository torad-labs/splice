// NEW: recovery menus, post-enable managed-policy/agy checks, and interactive hooks for `splice desktop on`.
package splice.app.cli.desktop

import splice.app.cli.hook.StreamTerminal
import splice.app.cli.setup.ManagedPolicyOutcome
import splice.app.cli.setup.RecoveryOption
import splice.app.cli.setup.SetupAgyCheck
import splice.app.cli.setup.SetupCommand
import splice.app.cli.setup.SetupManagedPolicy
import splice.app.cli.setup.SetupRecovery
import splice.app.desktop.setup.MacDesktopLauncher
import splice.app.mcp.McpHarnessDiscovery
import splice.app.mcp.McpHarnessSync
import splice.core.config.UserHome
import splice.core.mcp.McpHarness
import splice.core.terminal.TerminalOutput
import splice.core.util.Cancellables
import splice.core.util.EnvReader
import splice.core.util.HandledFailures
import splice.core.util.SafeFailureText
import splice.lifecycle.seatd.SeatdCompanion
import splice.topology.TopologyStatePaths

/** Syncs Antigravity (`agy`) MCP servers right after Claude Desktop is enabled when `agy` is installed. */
internal fun interface AgyMcpSyncHook {
    fun sync()
}

/** Ensures the macOS `Claude (Splice).app` launcher is installed/refreshed after Claude Desktop is enabled. */
internal fun interface DesktopLauncherHook {
    fun ensure()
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
    val setup: SetupFallback,
    val agyMcpSync: AgyMcpSyncHook = AgyMcpSyncHook {},
    val desktopLauncher: DesktopLauncherHook = DesktopLauncherHook {},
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

    /** Installs/merges the Code-tab wrapper, ensures the macOS Applications launcher, checks agy readiness, and
     *  syncs agy MCP servers after Desktop enable. */
    suspend fun afterEnabled(allowSudo: Boolean = true): ManagedPolicyOutcome {
        val outcome = managedPolicy.install(allowSudo = allowSudo)
        desktopLauncher.ensure()
        agyCheck.check()
        agyMcpSync.sync()
        return outcome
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
        // Claude Desktop reads MDM managed configurations (/Library/Managed Preferences/ on macOS,
        // /etc/claude-desktop/managed-settings.json on Linux) in side-by-side profiles too, ignoring local
        // configLibrary entries, so never offer side-by-side as an MDM bypass.
        val picked = recovery.choose(
            "Organization managed configuration blocks Claude Desktop (including side-by-side profiles). " +
                "Choose how to continue:",
            MDM_RECOVERY_OPTIONS,
            defaultIndex = 0,
        )
        return when (picked) {
            0 -> {
                out.line("Run: splice launch claude")
                0
            }
            1 -> {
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
        stdin: StreamTerminal,
        seatd: SeatdCompanion,
    ): DesktopCommandHooks {
        val recovery = SetupRecovery(out, stdin)
        return DesktopCommandHooks(
            recovery = recovery,
            managedPolicy = SetupManagedPolicy(env, out, recovery),
            agyCheck = SetupAgyCheck(env, out, recovery, seatd = seatd),
            setup = SetupFallback { SetupCommand(env = env).setup() },
            agyMcpSync = AgyMcpSyncHook { syncAgyMcpIfInstalled(env, out) },
            desktopLauncher = DesktopLauncherHook { MacDesktopLauncher.ensure(env, out) },
        )
    }

    internal fun syncAgyMcpIfInstalled(env: EnvReader, out: TerminalOutput) {
        val home = UserHome.dir(env)
        if (McpHarness.AGY !in McpHarnessDiscovery(home, env).detectedHarnesses()) return
        val paths = TopologyStatePaths(env).current()
        Cancellables.runCatchingBestEffort { McpHarnessSync(home, paths, env).syncAgyNow() }
            .onSuccess { outcome ->
                when {
                    outcome.ok && outcome.changed ->
                        out.line("Synced Antigravity (agy) MCP servers (${outcome.detail}).")
                    !outcome.ok ->
                        out.line("Note: could not sync Antigravity (agy) MCP servers (${outcome.detail}).")
                }
            }
            .onFailure { failure ->
                HandledFailures.record("desktop.on.agy_mcp_sync", failure)
                out.line("Note: could not sync Antigravity (agy) MCP servers (${SafeFailureText.render(failure)}).")
            }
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
    RecoveryOption("Use terminal splice launch claude"),
    RecoveryOption("Show blocking path"),
)

private val NO_PROVIDER_RECOVERY_OPTIONS = listOf(
    RecoveryOption("Connect a provider now (splice setup)"),
    RecoveryOption("Cancel"),
)

private const val MDM_REFUSAL_MARKER = "a managed configuration decides"
private const val NO_PROVIDER_MARKER = "no provider is in the door"
