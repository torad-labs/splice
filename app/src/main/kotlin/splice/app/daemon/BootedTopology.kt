// NEW: the booted topology's identity and what it declared, as one value. It does not hold the Topology: only Daemon
// does, and a second read of the file the heads were built from can differ from the heads themselves.
package splice.app.daemon

import splice.auth.claude.ClaudeLoginLocation
import splice.core.harness.HarnessCatalog
import splice.core.topology.RemoteConfig
import splice.core.topology.ShareConfig
import splice.core.topology.SwitchedOff
import splice.models.roster.DeclaredHeads
import splice.modeshost.DeclaredExtensions
import splice.topology.TopologySnapshot
import java.nio.file.Path

/** The booted config's identity and what it declared, which an edit of the file since does not change. */
internal data class BootedTopology(
    /** JW-04: sha-256 of the parsed bytes. Empty when no topology was loaded. */
    val digest: String = "",
    /** The resolved path the digest was taken from, or null when there is no file. */
    val path: Path? = null,
    val models: BootedModelSources = BootedModelSources(),
    /** V4-162: the version the daemon RUNS, which a window-only edit moves (TopologyWindows). Null =
     *  nothing re-reads the file, so the booted [digest] is the running one and any change is stale. */
    val running: RunningTopology? = null,
    /** Nov 12, 2026: `[daemon] alert_command` as booted: the operator's own program for what cannot wait for the
     *  console. Empty when none is set. */
    val alertCommand: List<String> = emptyList(),
    /** `[daemon] reserved_peer_names` as booted: the names no peer may register on this install, beyond the built-in
     *  ones. Empty when none is set. */
    val reservedPeerNames: Set<String> = emptySet(),
    val launches: LaunchTopology = LaunchTopology(),
    val snapshot: TopologySnapshot? = path?.let { TopologySnapshot(it) },
    /** `[share] port` as booted: where this machine's share listener answers, and where a send to `<peer>@<machine>`
     *  reaches the other machine's (docs/peers.md, "Message a session on another machine"). */
    val sharePort: Int = ShareConfig().port,
    /** `[share] enabled` as booted: whether this daemon keeps stand-ins for the sessions on the owner's other machines
     *  (docs/peers.md, "Sessions on your other machines"). */
    val shareEnabled: Boolean = false,
    /** The capability tables as booted, and the file they are in: what GET /api/mods lists beside the mods and the
     *  modes. */
    val extensions: DeclaredExtensions? = null,
) {
    val declaredHeads: DeclaredHeads get() = models.declaredHeads
}

/** The model sources mapped from the booted topology, without handing the full topology to the control plane. */
internal data class BootedModelSources(
    val declaredHeads: DeclaredHeads = DeclaredHeads { emptyMap() },
    /** Head and books keys whose catalog membership comes from a dynamic provider pool. */
    val poolCatalogKeys: Map<String, String> = emptyMap(),
)

internal data class LaunchTopology(
    /** `[remote.*]` as booted, the commands this machine runs on another machine: the ones whose address is that
     *  machine's door place a session launched on it (LaunchDoors, door-sessions). */
    val remote: Map<String, RemoteConfig> = emptyMap(),
    val harnesses: HarnessCatalog = HarnessCatalog(),
    val logins: List<ClaudeLoginLocation> = emptyList(),
    /** `[daemon] client_scripts` as booted: whether a terminal session on the door runs GPT's scripts itself. */
    val clientScripts: Boolean = true,
)

/** V4-162: which splice.toml version the daemon runs, and whether the file has moved past it in a way
 *  only a restart applies — what /health publishes as topologyDigest and topologyStale. */
internal interface RunningTopology {
    fun digest(): String

    fun stale(): Boolean

    fun off(): List<SwitchedOff> = emptyList()
}
