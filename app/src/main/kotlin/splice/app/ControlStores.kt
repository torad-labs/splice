// NEW: the console's stores and its one publisher, moved out of ControlPlane.kt by their own seam, behavior unchanged
// (concentration). Built in the order ControlPlane built them; ControlPlane hands each one on by
// reference, so the heads, the routes and the publisher still share the same instance of each.
package splice.app

import splice.app.control.ControlServer
import splice.app.daemon.BootedTopology
import splice.app.head.SESSION_FALLBACKS_FILE
import splice.app.head.SessionFallbackStore
import splice.app.modes.PersonMcpNames
import splice.core.config.UserHome
import splice.core.perf.KeptHistory
import splice.core.topology.ProviderConfig
import splice.diagnostics.doctor.accounts.LOGIN_ALERTS_FILE
import splice.diagnostics.doctor.accounts.LoginAlerting
import splice.diagnostics.probe.PlaygroundProviders
import splice.diagnostics.probe.UpstreamPlaygroundProbe
import splice.mods.ReservedProjectNames
import splice.mods.events.ModEventText
import splice.mods.events.ModSecretSources
import splice.mods.events.ModTurns
import splice.mods.run.ModRunner
import splice.mods.sessions.ModLaunches
import splice.mods.sessions.ModSessionLedger
import splice.mods.sessions.ModSessionTracker
import splice.sessions.prompt.TeamSlotInstructions
import splice.sessions.registry.ForegroundTools
import splice.upstream.LifecycleScope
import splice.usage.alerts.AlertCommand
import splice.usage.alerts.AlertDelivery
import splice.usage.alerts.WebhookClient
import splice.usage.sources.PerfSourceFiles

/** The JAR modes' MCP server names, held so a project package yields them. */
internal fun interface ModeServerNames {
    operator fun invoke(): Set<String>
}

internal class ControlStores(
    /** The daemon's shared environment: its state, its settings, its management key and its log sink. */
    private val daemon: DaemonEnvironment,
    private val probeScope: LifecycleScope,
    private val modeServers: ModeServerNames = ModeServerNames { emptySet() },
) {
    /** V4-131: the daemon's ONE team store: the routes edit it and every head's slot resolver reads it. */
    val teams = ConsoleWiring.teamStore(daemon.statePaths, daemon.log)

    /** V4-133 (FEATURES.md §5/§6): the daemon's ONE budget and alert-settings stores. */
    val budgets = ConsoleWiring.budgetStore(daemon.statePaths)
    val alerts = ConsoleWiring.alertStore(daemon.statePaths)

    /** One shared webhook transport reused across budget/login alert deliveries and `/api/alerts/test`. */
    val webhooks = WebhookClient()

    // The window a person set on Settings > Your data, read at every use so shortening it needs no
    // restart: this one reader is what every head's perf, archive and economics store asks.
    val perfRows = PerfSourceFiles(daemon.statePaths, KeptHistory { daemon.config.getConfig().historyWindow })
    val foregroundTools = ForegroundTools()
    val mods = splice.mods.install.InstalledMods(daemon.statePaths)
    val personMcpNames = PersonMcpNames(UserHome.dir(daemon.statePaths.envReader), daemon.statePaths)
    val modProjects = splice.mods.ModProjects(
        daemon.statePaths,
        daemon.log,
        registration = splice.desktop.ProjectRegistration(UserHome.dir(daemon.statePaths.envReader)),
        reserved = ReservedProjectNames { mods.globalNames() + modeServers() + personMcpNames.names() },
    )
    val modRunner = ModRunner(daemon.statePaths, mods, daemon.log, projects = modProjects)
    private val modSecrets = ModSecretSources(daemon.statePaths.envReader)
    val modText = ModEventText(modSecrets)
    private val modLedger = ModSessionLedger(
        daemon.statePaths.modsDir,
        daemon.statePaths.stateDir,
        daemon.log,
        KeptHistory { daemon.config.getConfig().historyWindow },
    )
    val modSessions = ModSessionTracker(modRunner.events, modLedger, modText)
    val modLaunches = ModLaunches(
        daemon.statePaths.modsDir,
        daemon.log,
        installed = mods,
        sessionEvents = modSessions,
        projects = modProjects,
    )
    val modTurns = ModTurns(modRunner.events, modLaunches, modSessions, modText, daemon.log)

    fun rememberModCredentials(providers: Map<String, ProviderConfig>) {
        modSecrets.providers = providers
    }

    /** Nov 13, 2026: the model each session named to fall back to while the one it asks for is held on every login: the
     *  Sessions routes set it, and every head's turns read it. */
    val sessionFallbacks = SessionFallbackStore(daemon.statePaths.stateDir.resolve(SESSION_FALLBACKS_FILE))

    /** V4-444: each assembled head's provider, registered by ManagedHeadFactory, so the Playground sends
     *  through the head's own request builder rather than a hand-built copy of it. */
    val playgroundProviders = PlaygroundProviders()

    /** V4-133: POST /api/playground's ONE upstream probe, sending through [playgroundProviders]. Deviation, Oct 12,
     *  2026: the send is recorded like a request and weighed by its command's budget (see
     *  UpstreamPlaygroundProbe). */
    val playground = UpstreamPlaygroundProbe(playgroundProviders)

    /** Nov 12, 2026: tells the operator when a command is on the last login that can serve its sessions, through
     *  splice.toml's `[daemon] alert_command` and the webhook saved here in [alerts]. */
    fun loginAlerting(srv: ControlServer, booted: BootedTopology): LoginAlerting = LoginAlerting(
        srv.accountRoster(),
        AlertCommand(booted.alertCommand),
        AlertDelivery(alerts, daemon.log, probeScope, webhooks),
        daemon.statePaths.stateDir.resolve(LOGIN_ALERTS_FILE),
        daemon.log,
    )

    val activity = ConsoleWiring.activityStores(daemon.statePaths, daemon.config)
    val spending = ConsoleWiring.budgetEnforcement(perfRows, budgets, alerts, probeScope, daemon.log, webhooks)

    /** V4-134: the daemon's ONE console publisher, which every head reports through. */
    val console = ConsoleEventPublisher(
        activity,
        slots = TeamSlotInstructions(teams, ConsoleWiring.sessionAddress(daemon.statePaths)),
        // V4-133 review: the budgets and alerts above, enforced on every head's turns (BudgetWiringPinTest).
        budgets = spending,
        // V4-252: a SendMessage name is stored with the session holding it then (ConsoleActivityPublishTest).
        names = ConsoleWiring.nameHolders(daemon.statePaths),
        // 2026-10-19: the tools a session is inside, read from the wire, feed the registry's heard-from time.
        foreground = foregroundTools,
    )
}
