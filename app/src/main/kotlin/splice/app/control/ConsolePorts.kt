package splice.app.control

import splice.accounts.claude.ClaudeLoginPlaces
import splice.accounts.signin.ConsoleAccounts
import splice.app.head.SessionFallbackStore
import splice.core.mcp.McpInventory
import splice.core.mcp.McpSharing
import splice.core.usage.QuotaReadFailureSource
import splice.diagnostics.doctor.DoctorFixes
import splice.diagnostics.doctor.DoctorReport
import splice.diagnostics.playground.PlaygroundProbe
import splice.head.wire.WireTaps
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

/** Mounts depend on their read-only slice. Only the control root composes all the slices. */
internal interface ConsolePorts :
    AccountMountPorts,
    FleetMountPorts,
    ModeMountPorts,
    LaunchMountPorts,
    SessionMountPorts,
    TurnMountPorts,
    UsageMountPorts

internal interface AccountMountPorts : AccountPorts, GatewayPorts
internal interface FleetMountPorts : AccountPorts, SetupPorts
internal interface ServerMountPorts : SetupPorts, GatewayPorts
internal interface ModeMountPorts : ModPorts, ServerMountPorts
internal interface LaunchMountPorts : ModPorts, SessionPorts, ObservationPorts, GatewayPorts
internal interface SessionMountPorts : ModPorts, SessionPorts, ObservationPorts, AccountPorts, GatewayPorts
internal interface TurnMountPorts : SessionPorts, ObservationPorts, SetupPorts
internal interface UsageMountPorts : UsagePorts, SessionPorts, ObservationPorts, AccountPorts

internal interface ModPorts {
    val mods: splice.mods.install.InstalledMods?
    val modRunner: splice.mods.run.ModRunner?
    val modLaunches: splice.mods.sessions.ModLaunches?
    val projectCalls: splice.modeshost.ProjectToolCalls?
}

internal data class ModPortsWiring(
    override val mods: splice.mods.install.InstalledMods,
    override val modRunner: splice.mods.run.ModRunner,
    override val modLaunches: splice.mods.sessions.ModLaunches,
    override val projectCalls: splice.modeshost.ProjectToolCalls?,
) : ModPorts

internal interface SessionPorts {
    val activity: ActivityStores?
    val teams: TeamStore?
    val sessionDriver: SessionDriver?
    val processes: ProcessReads?
    val sessionFallbacks: SessionFallbackStore?
    val compaction: CompactionInstructions?
}

internal data class SessionPortsWiring(
    override val activity: ActivityStores,
    override val teams: TeamStore,
    override val sessionDriver: SessionDriver,
    override val processes: ProcessReads,
    override val sessionFallbacks: SessionFallbackStore,
    override val compaction: CompactionInstructions,
) : SessionPorts

internal interface ObservationPorts {
    val performance: splice.usage.observability.PerfTelemetry?
    val turns: ConsoleTurnPorts
    val wires: WireTaps?
    val traceDir: Path?
    val turnStatistics: StatePaths?
    val gatewayBooks: GatewayBooksSource?
}

internal data class ObservationPortsWiring(
    override val performance: splice.usage.observability.PerfTelemetry,
    override val turns: ConsoleTurnPortsWiring,
    override val wires: WireTaps,
    override val traceDir: Path,
    override val turnStatistics: StatePaths,
    override val gatewayBooks: GatewayBooksSource,
) : ObservationPorts

internal interface UsagePorts {
    val budgets: BudgetStore?
    val alerts: AlertStore?
    val budgetSpending: BudgetEnforcement?
    val mcpInventory: McpInventory?
    val mcpSharing: McpSharing?
    val mcpAttached: McpAttached?
}

internal data class UsagePortsWiring(
    override val budgets: BudgetStore,
    override val alerts: AlertStore,
    override val budgetSpending: BudgetEnforcement,
    override val mcpInventory: McpInventory,
    override val mcpSharing: McpSharing,
    override val mcpAttached: McpAttached,
) : UsagePorts

internal interface AccountPorts {
    val accounts: ConsoleAccounts?
    val claudeLogins: ClaudeLoginPlaces?
    val keys: KeyStore?
    val quotaReadFailures: QuotaReadFailureSource?
    val declaredHeads: DeclaredHeads?
    val localRuntimes: LocalRuntimes?
}

internal data class AccountPortsWiring(
    override val accounts: ConsoleAccounts,
    override val claudeLogins: ClaudeLoginPlaces,
    override val keys: KeyStore,
    override val quotaReadFailures: QuotaReadFailureSource,
    override val declaredHeads: DeclaredHeads,
    override val localRuntimes: LocalRuntimes?,
) : AccountPorts

internal interface SetupPorts {
    val doctor: DoctorReport?
    val doctorFixes: DoctorFixes?
    val add: AddConsole?
    val topology: TopologyWriter?
    val wrapperBin: Path?
    val playground: PlaygroundProbe?
    val lifecycle: LifecyclePorts
}

internal data class SetupPortsWiring(
    override val doctor: DoctorReport,
    override val doctorFixes: DoctorFixes,
    override val add: AddConsole,
    override val topology: TopologyWriter?,
    override val wrapperBin: Path?,
    override val playground: PlaygroundProbe,
    override val lifecycle: LifecyclePortsWiring,
) : SetupPorts

internal interface GatewayPorts {
    val modePolicies: splice.modeshost.ModePolicyResolver?
    val modeLaunchClaims: splice.modeshost.ModeLaunchClaimer?
    val modes: splice.modeshost.DaemonModes?
    val desktop: splice.app.desktop.DaemonDesktop?
    val serverMode: ServerModeSource?

    /** What the booted splice.toml declares of extensions beside the modes: what GET /api/mods lists after them. */
    val declaredExtensions: splice.modeshost.DeclaredExtensions?
}

internal data class GatewayPortsWiring(
    override val modePolicies: splice.modeshost.ModePolicyResolver,
    override val modeLaunchClaims: splice.modeshost.ModeLaunchClaimer,
    override val modes: splice.modeshost.DaemonModes?,
    override val desktop: splice.app.desktop.DaemonDesktop?,
    override val serverMode: ServerModeSource?,
    override val declaredExtensions: splice.modeshost.DeclaredExtensions? = null,
) : GatewayPorts

internal class LiveConsoleWiring(
    mod: ModPortsWiring,
    session: SessionPortsWiring,
    observation: ObservationPortsWiring,
    usage: UsagePortsWiring,
    account: AccountPortsWiring,
    setup: SetupPortsWiring,
    gateway: GatewayPortsWiring,
) : ConsolePorts,
    ModPorts by mod,
    SessionPorts by session,
    ObservationPorts by observation,
    UsagePorts by usage,
    AccountPorts by account,
    SetupPorts by setup,
    GatewayPorts by gateway
