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

/** Test doubles can simulate outages between requests without exposing any setters to the daemon. */
internal val ControlServer.fixture: FixturePorts get() = ports as FixturePorts

internal class FixturePorts : ConsolePorts {
    override var modePolicies: splice.modeshost.ModePolicyResolver? = null
    override var modeLaunchClaims: splice.modeshost.ModeLaunchClaimer? = null
    override var performance: splice.usage.observability.PerfTelemetry? = null
    override var mods: splice.mods.install.InstalledMods? = null
    override var modRunner: splice.mods.run.ModRunner? = null
    override var modLaunches: splice.mods.sessions.ModLaunches? = null
    override var projectCalls: splice.modeshost.ProjectToolCalls? = null
    override var compaction: CompactionInstructions? = null
    override var activity: ActivityStores? = null
    override var teams: TeamStore? = null
    override var sessionDriver: SessionDriver? = null
    override var processes: ProcessReads? = null
    override var declaredHeads: DeclaredHeads? = null
    override var doctor: DoctorReport? = null
    override var doctorFixes: DoctorFixes? = null
    override var topology: TopologyWriter? = null
    override var accounts: ConsoleAccounts? = null
    override var claudeLogins: ClaudeLoginPlaces? = null
    override var serverMode: ServerModeSource? = null
    override var desktop: splice.app.desktop.DaemonDesktop? = null
    override var gatewayBooks: GatewayBooksSource? = null
    override var modes: splice.modeshost.DaemonModes? = null
    override var declaredExtensions: splice.modeshost.DeclaredExtensions? = null
    override var quotaReadFailures: QuotaReadFailureSource? = null
    override var sessionFallbacks: SessionFallbackStore? = null
    override var budgets: BudgetStore? = null
    override var budgetSpending: BudgetEnforcement? = null
    override var mcpInventory: McpInventory? = null
    override var mcpSharing: McpSharing? = null
    override var mcpAttached: McpAttached? = null
    override var alerts: AlertStore? = null
    override var playground: PlaygroundProbe? = null
    override var keys: KeyStore? = null
    override var add: AddConsole? = null
    override var localRuntimes: LocalRuntimes? = null
    override var traceDir: Path? = null
    override var turnStatistics: StatePaths? = null
    override var wrapperBin: Path? = null
    override var wires: WireTaps? = null
    override val lifecycle = FixtureLifecycle()
    override val turns = FixtureTurns()
}

internal class FixtureTurns : ConsoleTurnPorts {
    override var providerTraces: Map<String, TurnsHead> = emptyMap()
    override var codeMode: HeadCodeModeControls? = null
    override var foreground: ForegroundToolActivity? = null
    override var live: LiveTurnsByHead? = null
    override var replies: LiveReplies? = null
}

internal class FixtureLifecycle : LifecyclePorts {
    override var upgrade: UpgradeStatus? = null
    override var upgradeChecks: UpgradeChecks? = null
    override var upgradeRuns: UpgradeRuns? = null
    override var supervised: DaemonSupervised? = null
    override var keyRotation: KeyRotation? = null
    override var handOver: HandOver? = null
    override var gatewayRoutes: GatewayRoutes? = null
    override val successor: splice.lifecycle.restart.DaemonSuccessor? = null
}
