// NEW: `splice status` — the "is it working / what can I use" view a user reaches for. Nov 30, 2026 (0.7.0): what is
// served is the running daemon's lineup (GET /api/gateway), one row per provider; with the daemon stopped, or
// running another version, it says that is unknown rather than guessing from splice.toml. The install's own facts (the
// config, the jar, prices) are read here.

package splice.setup.status

import splice.client.wrap.WrapProfile
import splice.core.GATEWAY_VERSION
import splice.core.terminal.CliPalette
import splice.core.terminal.ColorDepthProbe
import splice.core.terminal.TerminalOutput
import splice.core.topology.CLAUDE_COMMAND
import splice.core.topology.CLAUDE_SPLICE_COMMAND
import splice.core.topology.Topology
import splice.core.util.EnvReader
import splice.daemonclient.DaemonProbe
import splice.daemonclient.DaemonSettings
import splice.daemonclient.HealthProbe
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
import splice.share.server.JoinedGateways
import splice.share.server.ServerLogins
import splice.storage.config.RunningJar
import splice.storage.config.StatePaths
import splice.topology.HeldBack
import splice.topology.TopologyLoader
import splice.topology.TopologyStatePaths

/** What listens on a control port, as its /health says. */
internal fun interface StatusHealthProbe {
    operator fun invoke(port: Int): HealthProbe
}

/** The `status` verb (Kotlin style law, 2026-08-15: main sources carry no top-level functions). The printed table
 *  lives on StatusTable. */
internal class StatusCommand(
    private val out: TerminalOutput,
    private val err: TerminalOutput,
    jar: RunningJar,
    private val healthProbe: StatusHealthProbe = StatusHealthProbe(DaemonProbe::statusHealth),
    private val accountPools: AccountPoolRead = JdkAccountPoolRead(),
    private val localRuntimes: LocalRuntimeReach = LocalRuntimeReach(),
    private val gateway: GatewaySource = LoopbackGateway(),
) {

    private val extras = StatusExtras(accountPools, out, jar)
    private val modeLines = ModeLines()

    internal fun status(envReader: EnvReader) {
        val topology = TopologyLoader.loadForBoot(TopologyLoader.configPath(envReader)).topology
        val paths = TopologyStatePaths(envReader).of(topology)
        val port = DaemonSettings(err).controlPort(envReader)
        val probe = healthProbe(port)
        val health = (probe as? HealthProbe.Up)?.view
        val daemon = StatusDaemon(probe, port)
        // ONE palette per call, from the env this call was handed — the same env every row reads, so NO_COLOR set
        // there reaches the output.
        val palette = CliPalette(ColorDepthProbe(envReader).depth())

        // The daemon's state rides on the wordmark line rather than taking a labelled row of its own: it is one fact,
        // and a row per fact pushed the answer below the fold on a short terminal.
        out.line("  " + palette.paint(palette.strong, "splice $GATEWAY_VERSION") + "     " + daemon.line(palette))
        health?.topology?.switchedOff?.forEach { out.line("  ! " + it.text()) }
        clientVersionWarning(health)?.let { out.line("  " + palette.paint(palette.strain, "! $it")) }
        out.line("")
        val lineup = if (health != null && daemon.up) {
            lineup(health, port, topology, envReader, palette)
        } else {
            sayUnknown(daemon.unread(launchCommand(paths)), palette)
            null
        }
        joined(topology, envReader, palette)
        out.line("")
        val readiness = GatewayReadiness(topology, lineup)
        val next = if (readiness.state == GatewayState.MODELS) {
            palette.paint(palette.live, start(lineup, launchCommand(paths)))
        } else {
            palette.paint(palette.quiet, readiness.state.status)
        }
        out.line("  $next")
        if (lineup != null) extras.printAccounts(port, envReader, lineup, palette)
        extras.printCapabilities(topology, palette)
        // The modes the door adds (modes/README.md), as the running daemon has them.
        if (daemon.up) modes(port, envReader)
        out.line("")
        // Paths sink below the table: they are reference, not the answer.
        out.line("  " + palette.paint(palette.quiet, "config   ${TopologyLoader.configPath(envReader)}"))
        out.line("  " + palette.paint(palette.quiet, "jar      ${extras.jarLine()}"))
        // Nov 12, 2026: the daemon fetches its price table once an hour, so the table in use and where it came from
        // are said where a person looks.
        val prices = PriceTableLine(
            paths.publishedRatesFile,
            on = HeldBack(topology).daemon().refreshPrices != false,
        )
        out.line("  " + palette.paint(palette.quiet, prices.line()))
        // The console is named here because nothing a person runs on a new install named it (Nov 11, 2026).
        val console = "console  splice console opens accounts, models and usage in a browser"
        out.line("  " + palette.paint(palette.quiet, console))
    }

    internal fun clientVersionWarning(health: HealthView?): String? = health?.client?.versionWarning

    /** Each gateway this machine joined, asked now: one that is off or refuses the key is said with why. */
    private fun joined(topology: Topology, envReader: EnvReader, palette: CliPalette) {
        val logins = ServerLogins(TopologyStatePaths(envReader).of(topology).serverLoginsDir)
        JoinedGateways(logins).readings(topology).forEach {
            out.line("  " + palette.paint(if (it.refusal == null) palette.quiet else palette.strain, it.said()))
        }
    }

    /** What the gateway serves is the daemon's to say: where it can't, status says so and [why] rather than reading
     *  splice.toml and credential files as if they were the answer. */
    private fun sayUnknown(why: String, palette: CliPalette) =
        out.line("  " + palette.paint(palette.strain, "what the gateway serves is unknown: $why"))

    /** What the gateway serves, as a table, and the lineup it was read from; null when it can't be read. */
    private fun lineup(
        health: HealthView,
        port: Int,
        topology: Topology,
        envReader: EnvReader,
        palette: CliPalette,
    ): GatewayLineup? {
        val lineup = when (val read = gateway.read(port, envReader)) {
            is GatewayRead.Unknown -> {
                sayUnknown(read.reason, palette)
                return null
            }
            is GatewayRead.Read -> read.lineup
        }
        val quota = health.quota
        // V4-415: a local runtime is the operator's own process, so its silence is asked of it directly, at the
        // address its provider names.
        val served = lineup.served.map { it.key }.toSet()
        val readings = StatusReadings(
            quota.refusedUntil,
            localRuntimes.notAnswering(topology.providers.filterKeys { it in served }, envReader),
            quota.full,
            health.held,
            health.turns.refusing,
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

    private fun launchCommand(paths: StatePaths): String {
        val quiet = TerminalOutput { }
        return when {
            WrapProfile(paths).head().status().isWrapped -> CLAUDE_COMMAND
            InstallCommand(quiet, quiet).runsShim(CLAUDE_SPLICE_COMMAND, paths.envReader) -> CLAUDE_SPLICE_COMMAND
            else -> "splice launch claude"
        }
    }

    /** The modes the door adds, each on a line of its own after a blank one, as the running daemon has them. */
    private fun modes(port: Int, envReader: EnvReader) {
        modeLines.lines(port, envReader).also { if (it.isNotEmpty()) out.line("") }.forEach(out::line)
    }
}
