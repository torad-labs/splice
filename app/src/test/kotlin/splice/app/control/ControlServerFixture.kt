// NEW: the one place the control-server tests build a ControlServer and its /health body. Forty-odd rigs construct
// it, and the server's composition is changing (ControlServer takes its mounts instead of building them), so the
// construction lives here and each rig names only what it exercises. A rig that sets a silent runtime or a turn-path
// stall passes the same [HeadSignals] to both the health body and the server: the heads route and /health read them.
package splice.app.control

import splice.app.control.api.ControlAudit
import splice.app.control.api.ControlHealthReport
import splice.app.control.api.HeadReadiness
import splice.app.control.api.HeadSignals
import splice.app.control.api.TypedCommand
import splice.app.control.mount.ConsoleKey
import splice.app.control.mount.ControlGuard
import splice.app.provider.ServedTargets
import splice.configuration.topology.TopologyStale
import splice.core.config.Knob
import splice.core.failure.HeadVoice
import splice.core.util.LogSink
import splice.core.util.WallClock
import splice.core.version.ClientVersionTracker
import splice.head.admission.AdmissionErrorBody
import splice.head.awaitListening
import splice.http.ingress.HeapIngress
import splice.launch.wrap.WrappedClaudeLaunch
import splice.sessions.peer.store.PeerStore
import splice.storage.config.ConfigService
import splice.storage.config.MgmtKey
import splice.upstream.memory.JvmHeap

internal fun signalsFor(
    heads: Map<String, ManagedHead>,
    runtimeNotAnswering: RuntimeNotAnswering = RuntimeNotAnswering { emptyMap() },
    typed: TypedCommand = TypedCommand { null },
): HeadSignals = HeadSignals(heads, runtimeNotAnswering, typed = typed)

/** The readiness a rig reports: the heads it serves, how many failed, how many were configured, which are stalled. */
internal fun readinessFor(
    heads: Map<String, ManagedHead>,
    failedHeads: FailedHeads = FailedHeads { 0 },
    configuredHeads: Int = heads.size,
    turnPathStalled: TurnPathStalled = TurnPathStalled { emptyList() },
): HeadReadiness = HeadReadiness(heads, failedHeads, configuredHeads, turnPathStalled)

/** The /health body a rig serves. [signals] is the one the server's heads route reads too, so a rig passes the
 *  same value to [controlServerFor] and to here whenever the two must agree. */
internal fun healthFor(
    heads: Map<String, ManagedHead>,
    readiness: HeadReadiness = readinessFor(heads),
    signals: HeadSignals = signalsFor(heads),
    clientVersions: ClientVersionTracker = ClientVersionTracker(),
): ControlHealthReport = ControlHealthReport(
    readiness = readiness,
    signals = signals,
    topologyDigest = TopologyDigest { "" },
    topologyStale = TopologyStale { false },
    clientVersions = clientVersions,
)

/** The /health body of a rig whose running topology is [topologyDigest] and reads [topologyStale]. */
internal fun topologyHealthFor(
    heads: Map<String, ManagedHead>,
    topologyDigest: TopologyDigest = TopologyDigest { "" },
    topologyStale: TopologyStale = TopologyStale { false },
    readiness: HeadReadiness = readinessFor(heads),
): ControlHealthReport = ControlHealthReport(
    readiness = readiness,
    signals = signalsFor(heads),
    topologyDigest = topologyDigest,
    topologyStale = topologyStale,
    clientVersions = ClientVersionTracker(),
)

/** What guards a rig's control server: the management key it accepts, the log its audit lines go to, and the clock the
 *  console's single-use codes expire by. */
internal class ControlAuth(
    private val mgmtKey: MgmtKey,
    val log: LogSink,
    private val clock: WallClock = WallClock(System::currentTimeMillis),
) {
    /** The same guard ControlPlane builds: the production request cap, read from its one knob. */
    fun guard(): ControlGuard = ControlGuard(
        mgmtKey,
        ControlAudit(log),
        log,
        fixtureIngress(),
        console = ConsoleKey(mgmtKey, clock),
    )
}

/** The guard ControlPlane builds in front of the peer routes: [store]'s peers are admitted at the peer door, each by
 *  its own key, beside the management [key]. */
internal fun peerGuardFor(key: MgmtKey, log: LogSink, store: PeerStore): ControlGuard =
    ControlGuard(key, ControlAudit(log), log, fixtureIngress(), peers = store)

/** The ingress every guard here reads a request through: the production cap and idle limit, each from its knob. */
private fun fixtureIngress(): HeapIngress = HeapIngress(
    JvmHeap.budget,
    { Knob.MAX_REQUEST_BYTES.count().toInt() },
    AdmissionErrorBody(HeadVoice("splice", loginCommand = null)),
    readIdleMs = { Knob.INGRESS_READ_IDLE_MS.count() },
)

internal fun controlServerFor(
    port: Int,
    heads: Map<String, ManagedHead>,
    config: ConfigService,
    auth: ControlAuth,
    runtime: ControlRuntime = ControlRuntime(),
): ControlServer {
    // As ControlPlane wires it: the name a person types for the Claude head is read from the wrap a launch reads.
    val typed = runtime.launchService?.let { TypedCommand(WrappedClaudeLaunch(it.wrap)::typed) }
    val signals = signalsFor(heads, typed = typed ?: TypedCommand { null })
    return ControlServer(
        ControlListen(port),
        heads,
        config,
        auth.guard(),
        auth.log,
        // The health body and the server read one client-version tracker, as ControlPlane wires them.
        readings = ControlReadings(
            healthFor(heads, signals = signals, clientVersions = runtime.clientVersions),
            signals,
        ),
        ports = FixturePorts(),
        runtime = runtime,
    ).servingAsProviders(heads)
}

/** A rig on a port the OS picks with no heads, whose acts reach the providers in [served] by key as ControlPlane wires
 *  them for a gateway serving providers with no head. */
internal fun controlServerServing(served: ServedTargets, config: ConfigService, auth: ControlAuth): ControlServer {
    val runtime = ControlRuntime()
    val signals = signalsFor(emptyMap(), typed = TypedCommand { null })
    return ControlServer(
        ControlListen(0),
        emptyMap(),
        config,
        auth.guard(),
        auth.log,
        readings = ControlReadings(
            healthFor(emptyMap(), signals = signals, clientVersions = runtime.clientVersions),
            signals,
            served,
        ),
        ports = FixturePorts(),
        runtime = runtime,
    )
}

/** A rig whose /health body is [health], on a port the OS picks. */
internal fun controlServerWith(
    health: ControlHealthReport,
    heads: Map<String, ManagedHead>,
    config: ConfigService,
    auth: ControlAuth,
    runtime: ControlRuntime = ControlRuntime(),
): ControlServer = ControlServer(
    ControlListen(0),
    heads,
    config,
    auth.guard(),
    auth.log,
    readings = ControlReadings(health, signalsFor(heads)),
    ports = FixturePorts(),
    runtime = runtime,
).servingAsProviders(heads)

/** usage-gateway-turns (Nov 30, 2026): the usage, perf, economics and live-turn routes read the providers the gateway
 *  serves, never the heads. A rig's entries stand for those providers here, each under its own key, so a rig that feeds
 *  synthetic books reads them back on the routes as a daemon reads its providers'. A family a rig declares late, on
 *  `declaredHeads`, is the family its provider is read with, as a provider's own config names one. */
internal fun ControlServer.servingAsProviders(heads: Map<String, ManagedHead>): ControlServer =
    also { fixture.gatewayBooks = providerBooks(heads) { key -> ports.declaredHeads?.invoke()?.get(key)?.family } }

/** [heads] as the gateway's books of the providers they stand for, read at call time. */
internal fun providerBooks(
    heads: Map<String, ManagedHead>,
    family: (String) -> String? = { null },
): GatewayBooksSource = GatewayBooksSource {
    heads.values.map { managed ->
        GatewayBooks(
            provider = managed.head.key,
            key = managed.head.key,
            sources = managed.sources,
            usageWarning = managed.usageWarning,
            billing = GatewayBilling(
                managed.authSurface.authKind,
                family(managed.head.key),
                managed.statusline.catalog,
            ),
            accounts = managed.authSurface.accountPool,
            clientWindows = managed.statusline.clientWindows,
        )
    }
}

/** Establish loopback readiness before a route test makes its first, non-retried request. */
internal suspend fun ControlServer.startListening() {
    start()
    awaitListening(listeningPort)
}
