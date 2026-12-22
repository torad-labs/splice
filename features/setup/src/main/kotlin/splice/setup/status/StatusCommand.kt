// NEW: `splice status` — the "is it working / what can I use" view a user reaches for. Nov 30, 2026 (0.7.0): what is
// served is the running daemon's lineup (GET /api/gateway), one row per provider; with the daemon stopped it says that
// is unknown rather than guessing from splice.toml. The install's own facts (the config, the jar, prices) are read here.

package splice.setup.status

import splice.client.wrap.WrappedHead
import splice.core.GATEWAY_VERSION
import splice.core.config.UserHome
import splice.core.terminal.CliPalette
import splice.core.terminal.ColorDepthProbe
import splice.core.terminal.TerminalOutput
import splice.core.topology.CLAUDE_COMMAND
import splice.core.topology.CLAUDE_SPLICE_COMMAND
import splice.core.topology.Topology
import splice.core.util.EnvReader
import splice.daemonclient.DaemonHealth
import splice.daemonclient.DaemonSettings
import splice.daemonclient.HealthView
import splice.daemonclient.gateway.GatewayLineup
import splice.daemonclient.gateway.GatewayRead
import splice.daemonclient.gateway.GatewayReadiness
import splice.daemonclient.gateway.GatewaySource
import splice.daemonclient.gateway.GatewayState
import splice.daemonclient.gateway.LoopbackGateway
import splice.diagnostics.doctor.accounts.AccountPoolRead
import splice.diagnostics.doctor.accounts.JdkAccountPoolRead
import splice.diagnostics.probe.LocalRuntimeReach
import splice.launch.install.InstallCommand
import splice.storage.config.RunningJar
import splice.topology.TopologyLoader
import splice.topology.TopologyStatePaths

/** The daemon's /health view for a control port, or null when nothing answers. */
internal fun interface StatusHealthProbe {
    operator fun invoke(port: Int): HealthView?
}

/** The `status` verb (Kotlin style law, 2026-08-15: main sources carry no top-level functions). The printed table
 *  lives on StatusTable. */
internal class StatusCommand(
    private val out: TerminalOutput,
    private val err: TerminalOutput,
    jar: RunningJar,
    private val healthProbe: StatusHealthProbe = StatusHealthProbe { port -> DaemonHealth().healthView(port) },
    private val accountPools: AccountPoolRead = JdkAccountPoolRead(),
    private val localRuntimes: LocalRuntimeReach = LocalRuntimeReach(),
    private val gateway: GatewaySource = LoopbackGateway(),
) {

    private val extras = StatusExtras(accountPools, out, jar)
    private val modeLines = ModeLines()

    internal fun status(envReader: EnvReader) {
        val topology = TopologyLoader.loadOrMaterialize(TopologyLoader.configPath(envReader))
        val port = DaemonSettings(err).controlPort(envReader)
        val health = healthProbe(port)
        val up = health?.version == GATEWAY_VERSION
        // ONE palette per call, from the env this call was handed — the same env every row reads, so NO_COLOR set
        // there reaches the output.
        val palette = CliPalette(ColorDepthProbe(envReader).depth())

        // The daemon's state rides on the wordmark line rather than taking a labelled row of its own: it is one fact,
        // and a row per fact pushed the answer below the fold on a short terminal.
        val daemonLine = if (up) {
            palette.paint(palette.live, "daemon running on $port")
        } else {
            palette.paint(palette.strain, "daemon stopped") +
                palette.paint(palette.quiet, " (starts on first launch)")
        }
        out.line("  " + palette.paint(palette.strong, "splice $GATEWAY_VERSION") + "     " + daemonLine)
        clientVersionWarning(health)?.let { out.line("  " + palette.paint(palette.strain, "! $it")) }
        out.line("")
        val lineup = lineup(health?.takeIf { up }, port, topology, envReader, palette)
        out.line("")
        val readiness = GatewayReadiness(topology, lineup)
        val next = if (readiness.state == GatewayState.MODELS) {
            palette.paint(palette.live, start(lineup, launchCommand(envReader)))
        } else {
            palette.paint(palette.quiet, readiness.state.status)
        }
        out.line("  $next")
        if (lineup != null) extras.printAccounts(port, envReader, lineup)
        extras.printCapabilities(topology)
        // The modes the door adds (modes/README.md), as the running daemon has them.
        if (up) modes(port, envReader)
        out.line("")
        val paths = TopologyStatePaths(envReader).of(topology)
        // Paths sink below the table: they are reference, not the answer.
        out.line("  " + palette.paint(palette.quiet, "config   ${TopologyLoader.configPath(envReader)}"))
        out.line("  " + palette.paint(palette.quiet, "jar      ${jarLine()}"))
        // Nov 12, 2026: the daemon fetches its price table once an hour, so the table in use and where it came from
        // are said where a person looks.
        val prices = PriceTableLine(
            paths.publishedRatesFile,
            on = topology.daemon.refreshPrices != false,
        )
        out.line("  " + palette.paint(palette.quiet, prices.line()))
        // The console is named here because nothing a person runs on a new install named it (Nov 11, 2026).
        val console = "console  splice console opens accounts, models and usage in a browser"
        out.line("  " + palette.paint(palette.quiet, console))
    }

    internal fun clientVersionWarning(health: HealthView?): String? = health?.client?.versionWarning

    /** What the gateway serves, as a table, and the lineup it was read from. That is the daemon's to say: with it
     *  stopped ([health] null), or not answering, it is unknown, and status says so rather than reading splice.toml
     *  and credential files as if they were the answer. */
    private fun lineup(
        health: HealthView?,
        port: Int,
        topology: Topology,
        envReader: EnvReader,
        palette: CliPalette,
    ): GatewayLineup? {
        val stopped = "the daemon is not running; `${launchCommand(envReader)}` starts it"
        val read = if (health != null) gateway.read(port, envReader) else GatewayRead.Unknown(stopped)
        if (read is GatewayRead.Unknown) {
            out.line("  " + palette.paint(palette.strain, "what the gateway serves is unknown: ${read.reason}"))
        }
        val lineup = (read as? GatewayRead.Read)?.lineup ?: return null
        val view = health ?: return lineup
        val quota = view.quota
        // V4-415: a local runtime is the operator's own process, so its silence is asked of it directly, at the
        // address its provider names.
        val readings = StatusReadings(
            quota.refusedUntil,
            localRuntimes.notAnswering(topology.providers, envReader),
            quota.full,
            view.held,
            view.turns.refusing,
        )
        if (lineup.providers.isNotEmpty() || lineup.unbuilt.isNotEmpty()) {
            StatusTable(palette).lines(lineup, readings).forEach(out::line)
        }
        return lineup
    }

    /** How a person starts the models above: the terminal launch command and /model, and Claude Desktop for a provider
     *  only Desktop runs. */
    private fun start(lineup: GatewayLineup?, claudeCommand: String): String {
        val terminal = "start    `$claudeCommand`, then /model to pick a model"
        val desktop = lineup?.served?.filter { it.desktopOnly }.orEmpty().map { it.key }
        return if (desktop.isEmpty()) terminal else "$terminal; ${desktop.joinToString(", ")} in Claude Desktop"
    }

    private fun launchCommand(envReader: EnvReader): String {
        val quiet = TerminalOutput { }
        return when {
            WrappedHead(UserHome.dir(envReader)).status().isWrapped -> CLAUDE_COMMAND
            InstallCommand(quiet, quiet).runsShim(CLAUDE_SPLICE_COMMAND, envReader) -> CLAUDE_SPLICE_COMMAND
            else -> "splice launch claude"
        }
    }

    /** The modes the door adds, each on a line of its own after a blank one, as the running daemon has them. */
    private fun modes(port: Int, envReader: EnvReader) {
        modeLines.lines(port, envReader).also { if (it.isNotEmpty()) out.line("") }.forEach(out::line)
    }

    /** DR-86 twin of doctor's jarCheck; lives on StatusExtras, kept here for the permanent arm's callers. */
    internal fun jarLine(): String = extras.jarLine()
}
