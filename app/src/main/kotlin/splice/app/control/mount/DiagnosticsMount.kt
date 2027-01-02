// NEW: LAYOUT-01 — the diagnostics capability's routes: the doctor report and the one never-recorded
// playground call (features/diagnostics), and the doctor fixes the console runs (V4-220 item 4).
package splice.app.control.mount

import io.ktor.server.request.receiveText
import io.ktor.server.routing.Route
import io.ktor.server.routing.get
import io.ktor.server.routing.post
import splice.app.control.ManagedHead
import splice.app.control.ModeMountPorts
import splice.app.control.PlaygroundHeadAdapter
import splice.app.control.SetupPorts
import splice.app.control.api.ControlHealthReport
import splice.app.control.api.HeadResolver
import splice.app.control.gateway.GatewaySnapshot
import splice.core.util.LogSink
import splice.daemonclient.HeadTrace
import splice.diagnostics.doctor.DaemonAnswers
import splice.diagnostics.doctor.DaemonAnswersSource
import splice.diagnostics.doctor.DoctorRoute
import splice.diagnostics.playground.PlaygroundRoute
import splice.diagnostics.playground.PlaygroundSource
import splice.mods.ModRows
import splice.storage.config.ConfigService

/** The daemon's own answers for its doctor, read in process (V4-230): the health payload, the heads roster,
 *  the auth body, each head's trace setting and tier gaps, the account roster, the gateway's lineup, and what
 *  `splice claude` reads. The reads belong to the mounts that serve them, so this assembles them from those mounts
 *  and never asks over loopback from inside the request the daemon is serving. */
internal class DaemonSelfAnswers(
    private val heads: Map<String, ManagedHead>,
    private val config: ConfigService,
    private val health: ControlHealthReport,
    private val fleet: FleetMount,
    private val accounts: AccountsMount,
    private val ports: ModeMountPorts,
) : DaemonAnswersSource {
    private val gateway = GatewaySnapshot()

    override suspend fun invoke(): DaemonAnswers = DaemonAnswers(
        health.json(),
        fleet.headsJson(),
        accounts.authJson(),
        heads.mapValues { (key, head) -> HeadTrace(head.sources.trace?.on ?: config.getConfig(key).trace) },
        unmappedTiers = heads.mapValues { (_, head) -> head.statusline.catalog?.unmappedTiers.orEmpty() },
        accounts = accounts.accountsJson(),
        gateway = lineup(),
        claude = ports.desktop?.opened?.claudeState()?.toString(),
        mods = ports.mods?.let { ModRows(it).all().toString() },
    )

    /** The /api/gateway answer, in process; null until the daemon's providers are up and the gateway is open. */
    private suspend fun lineup(): String? {
        val daemon = ports.desktop ?: return null
        val opened = daemon.opened ?: return null
        return gateway.build(daemon, opened, config).toString()
    }
}

/** [answers] is the daemon's own /health,
 *  /api/heads and /api/auth, which its doctor reads in process (V4-230). */
internal class DiagnosticsMount(
    resolver: HeadResolver,
    private val ports: SetupPorts,
    private val guard: ControlGuard,
    log: LogSink,
    private val answers: DaemonAnswersSource,
) {
    private val doctorRoute = DoctorRoute(log)
    private val playgroundRoute =
        PlaygroundRoute(PlaygroundHeadAdapter.lookup(resolver), PlaygroundSource { ports.playground })

    fun register(route: Route) {
        route.get("/api/doctor") { guard.guarded(call) { doctorRoute.doctorJson(call, ports.doctor, answers) } }
        route.post("/api/doctor/fix/{id}") { guard.guarded(call) { doctorRoute.fix(call, ports.doctorFixes, answers) } }
        route.post("/api/playground") { guard.guarded(call) { playgroundRoute.run(call.receiveText()).send(call) } }
    }
}
