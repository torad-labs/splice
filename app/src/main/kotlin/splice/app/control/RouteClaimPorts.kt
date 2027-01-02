package splice.app.control

import splice.accounts.claude.ClaudeLoginPlaces
import splice.accounts.signin.ConsoleAccounts
import splice.app.head.SessionFallbackStore
import splice.app.provider.codex.HeadCodeModeControls
import splice.core.client.ForegroundToolActivity
import splice.core.mcp.McpInventory
import splice.core.mcp.McpSharing
import splice.core.usage.QuotaReadFailureSource
import splice.diagnostics.doctor.DoctorFixes
import splice.diagnostics.doctor.DoctorReport
import splice.diagnostics.playground.PlaygroundProbe
import splice.head.TurnsHead
import splice.head.live.LiveReplies
import splice.head.turn.LiveTurnsByHead
import splice.head.wire.WireTaps
import splice.lifecycle.restart.DaemonSupervised
import splice.lifecycle.upgrade.UpgradeChecks
import splice.lifecycle.upgrade.UpgradeRuns
import splice.lifecycle.upgrade.UpgradeStatus
import splice.mcp.sources.McpAttached
import splice.models.list.LocalRuntimes
import splice.models.roster.DeclaredHeads
import splice.onboarding.AddConsole
import splice.sessions.activity.ActivityStores
import splice.sessions.http.teams.SessionDriver
import splice.sessions.teams.TeamStore
import splice.storage.compaction.CompactionInstructions
import splice.storage.config.KeyStore
import splice.storage.config.StatePaths
import splice.topology.TopologyWriter
import splice.usage.alerts.AlertStore
import splice.usage.budgets.BudgetEnforcement
import splice.usage.budgets.BudgetStore
import java.nio.file.Path

/** Isolated route enumeration and qualification probes only; never used by the serving daemon. */
internal class RouteClaimPorts(codeMode: HeadCodeModeControls? = null) : ConsolePorts {
    override val modePolicies: splice.modeshost.ModePolicyResolver? = null
    override val modeLaunchClaims: splice.modeshost.ModeLaunchClaimer? = null
    override val performance: splice.usage.observability.PerfTelemetry? = null
    override val mods: splice.mods.install.InstalledMods? = null
    override val modRunner: splice.mods.run.ModRunner? = null
    override val modLaunches: splice.mods.sessions.ModLaunches? = null
    override val projectCalls: splice.modeshost.ProjectToolCalls? = null
    override val compaction: CompactionInstructions? = null
    override val activity: ActivityStores? = null
    override val teams: TeamStore? = null
    override val sessionDriver: SessionDriver? = null
    override val processes: ProcessReads? = null
    override val declaredHeads: DeclaredHeads? = null
    override val doctor: DoctorReport? = null
    override val doctorFixes: DoctorFixes? = null
    override val topology: TopologyWriter? = null
    override val accounts: ConsoleAccounts? = null
    override val claudeLogins: ClaudeLoginPlaces? = null
    override val serverMode: ServerModeSource? = null
    override val desktop: splice.app.desktop.DaemonDesktop? = null
    override val gatewayBooks: GatewayBooksSource? = null
    override val modes: splice.modeshost.DaemonModes? = null
    override val declaredExtensions: splice.modeshost.DeclaredExtensions? = null
    override val quotaReadFailures: QuotaReadFailureSource? = null
    override val sessionFallbacks: SessionFallbackStore? = null
    override val budgets: BudgetStore? = null
    override val budgetSpending: BudgetEnforcement? = null
    override val mcpInventory: McpInventory? = null
    override val mcpSharing: McpSharing? = null
    override val mcpAttached: McpAttached? = null
    override val alerts: AlertStore? = null
    override val playground: PlaygroundProbe? = null
    override val keys: KeyStore? = null
    override val add: AddConsole? = null
    override val localRuntimes: LocalRuntimes? = null
    override val traceDir: Path? = null
    override val turnStatistics: StatePaths? = null
    override val wrapperBin: Path? = null
    override val wires: WireTaps? = null
    override val lifecycle = RouteClaimLifecycle()
    override val turns = RouteClaimTurns(codeMode)
}

internal class RouteClaimTurns(override val codeMode: HeadCodeModeControls?) : ConsoleTurnPorts {
    override val providerTraces: Map<String, TurnsHead> = emptyMap()
    override val foreground: ForegroundToolActivity? = null
    override val live: LiveTurnsByHead? = null
    override val replies: LiveReplies? = null
}

internal class RouteClaimLifecycle : LifecyclePorts {
    override val upgrade: UpgradeStatus? = null
    override val upgradeChecks: UpgradeChecks? = null
    override val upgradeRuns: UpgradeRuns? = null
    override val supervised: DaemonSupervised? = null
    override val keyRotation: KeyRotation? = null
    override val handOver: HandOver? = null
    override val gatewayRoutes: GatewayRoutes? = null
    override val successor: splice.lifecycle.restart.DaemonSuccessor? = null
}
