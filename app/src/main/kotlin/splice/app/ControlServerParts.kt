// NEW: the two control-server parts built from the daemon's environment alone, moved out of ControlPlane.kt by their
// own seam, behavior unchanged (concentration): the guard every control request passes, and the
// cold successor a restart hands the bound control port to.
package splice.app

import splice.app.cli.AdminSupport
import splice.app.control.ControlServer
import splice.app.control.api.ControlAudit
import splice.app.control.mount.ControlGuard
import splice.app.daemon.BootedTopology
import splice.app.peer.PeersWiring
import splice.control.mcp.APP_MCP_SLICE
import splice.core.config.UserHome
import splice.core.failure.HeadVoice
import splice.core.util.EnvReader
import splice.head.admission.AdmissionErrorBody
import splice.http.ingress.HeapIngress
import splice.lifecycle.restart.DetachedDaemonSuccessor
import splice.lifecycle.restart.SuccessorInstall
import splice.upstream.LifecycleScope
import splice.upstream.memory.JvmHeap
import java.nio.file.Path

internal class ControlServerParts(
    /** The daemon's shared environment: its state, its settings, its management key and its log sink. */
    private val daemon: DaemonEnvironment,
    private val topology: BootedTopology,
    /** This daemon's own environment, the one its state and settings were selected with, so a peer store is never
     *  read from the process defaults while the state it belongs to is read from an override. */
    private val env: EnvReader = daemon.statePaths.envReader,
) {
    private val config get() = daemon.config
    private val log get() = daemon.log

    /** The request cap is asked for at every request, not resolved here once: the console's own PATCH of
     *  maxRequestBytes reaches the control listener's guard without a restart, the same way it reaches a head. */
    fun guard(): ControlGuard = ControlGuard(
        daemon.mgmtKey,
        ControlAudit(log),
        log,
        HeapIngress(
            JvmHeap.budget,
            { config.getConfig().maxRequestBytes },
            // The control plane is no head: its refusals before a route speak as splice itself.
            AdmissionErrorBody(HeadVoice("splice", loginCommand = null)),
            readIdleMs = { config.getConfig().ingressReadIdleMs },
            bodies = JvmHeap.budget.requests,
        ),
        daemon.mcpAccess,
        // Oct 19, 2026: the peers whose own keys open Door.PEER (docs/specs/peer-messaging.md 3.1).
        PeersWiring(env).store(log, topology.reservedPeerNames),
    )

    /** Pin the environment override to the live state directory, not its parent: the wrong parent
     *  mints a second management key and strands the daemon's prior history after restart. */
    fun successorStateDir(): Path = daemon.statePaths.stateDir

    /** The peer helpers and their journals for [srv], over the same store [guard] admits peer keys from, running in
     *  [scope]. */
    fun wirePeers(srv: ControlServer, guard: ControlGuard, scope: LifecycleScope) {
        // A blank knob would hand systemd `--slice=`, which it rejects, so it falls back to the declared default.
        val slice = config.getConfig().mcpSlice.ifBlank { APP_MCP_SLICE }
        // The helpers and the journal read the same settings folder the store the guard admits from reads, so both
        // take this daemon's environment: a daemon selected by HOME or SPLICE_CONFIG keeps its peers to itself.
        srv.peerServices = PeersWiring(env).services(guard.peers, daemon.statePaths.stateDir, slice, scope, log)
            .copy(harnesses = topology.launches.harnesses)
    }

    /** The cold successor reuses this daemon's jar, home, config, state, and bound control port. */
    fun wireRestartSuccessor(srv: ControlServer, controlPort: Int) {
        srv.wireRestartSuccessor(
            DetachedDaemonSuccessor(
                AdminSupport.selfJar(),
                SuccessorInstall(UserHome.dir(), topology.path, successorStateDir(), controlPort),
                daemon.statePaths.logsDir,
                log,
            ),
        )
    }
}
