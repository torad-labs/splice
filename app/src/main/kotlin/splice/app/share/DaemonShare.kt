// LAN share (docs/specs/lan-share.md). The daemon's two parts of it: the launch of a
// command another machine serves (`[remote.*]`), which the launch service asks when no head here has the name, and the
// listener that offers this machine's heads to its other machines (`[share]`), opened once the heads and the control
// plane are up and closed first at stop. A listener that can't open (a port another program holds) is said in the log
// and leaves the rest of the daemon serving.
//
// Dec 21, 2026 (peers on the tailnet): the listener also takes peer messages from this machine's owner's other
// machines. It opens before the control plane builds the peer routes, so it reaches them through [DaemonShare.peers],
// set once they exist; until then a message is answered 503, to be tried again.
package splice.app.share

import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import splice.app.auth.claude.OWN_SIGN_IN_LABEL
import splice.app.control.ManagedHead
import splice.client.ClaudePolicy
import splice.core.process.LaunchMarker
import splice.core.server.SharedHead
import splice.core.server.SharedHeads
import splice.core.server.SharedLaunchRead
import splice.core.topology.Topology
import splice.core.util.Cancellables
import splice.core.util.LogSink
import splice.core.util.SafeFailureText
import splice.core.wire.HttpStatus
import splice.launch.LaunchSpec
import splice.launch.RemoteCommands
import splice.share.client.DoorMark
import splice.share.client.RemoteLaunches
import splice.share.client.RemoteTrees
import splice.share.server.ServerLogins
import splice.share.server.ShareDoor
import splice.share.server.ShareListener
import splice.share.server.ShareMachine
import splice.share.server.SharePeerAnswer
import splice.share.server.SharePeers
import splice.share.server.SharedLaunches
import splice.storage.config.ConfigService
import splice.storage.config.StatePaths
import splice.upstream.codemode.ProcessDispatchers
import java.nio.file.Files
import java.nio.file.Path

internal class DaemonShare(
    private val topology: Topology,
    private val log: LogSink,
    /** splice's state folder, where the first LAN-share build kept the machines that joined this one. */
    private val stateDir: Path,
) {
    /** What `splice login <server>` keeps of the servers a command here launches on with a key (server mode, F2). */
    private val logins = ServerLogins(StatePaths(baseOverride = stateDir).serverLoginsDir)

    @Volatile
    private var listener: ShareListener? = null

    /** The peer routes the listener hands a tailnet peer's message to, once the control plane has built them. */
    @Volatile
    var peers: SharePeers? = null

    /** The commands this machine runs on another's heads, launched from [trees] under [policy]. */
    fun remotes(trees: RemoteTrees, policy: ClaudePolicy): RemoteCommands {
        val mark = DoorMark(LaunchMarker.here, LaunchMarker.SPLICE_LAUNCH_KEY)
        return RemoteLaunches(topology.remote, trees, policy, ProcessDispatchers().io(), logins, mark)
    }

    /** Opens the listener when `[share]` turns it on, offering this machine's [door] (door-network) and nothing else. */
    fun open(door: ShareDoor? = null) {
        forgetJoins()
        if (!topology.share.enabled) return
        val machine = ShareMachine(log).name()
        val opened = ShareListener(topology.share, machine, ProcessDispatchers().io(), log, door, PeersWhenUp())
        Cancellables.runCatchingBestEffort { opened.start() }
            .onSuccess { listener = opened }
            .onFailure { failure ->
                val why = SafeFailureText.render(failure)
                log("[share] not sharing: the listener on :${topology.share.port} did not open: $why\n")
            }
    }

    fun close() {
        listener?.stop()
        listener = null
    }

    /** [peers] as they are at each request: answered 503 until the control plane has built them. */
    private inner class PeersWhenUp : SharePeers {
        override suspend fun send(machine: String, body: JsonObject?): SharePeerAnswer =
            peers?.send(machine, body) ?: notUp()

        override suspend fun list(machine: String): SharePeerAnswer = peers?.list(machine) ?: notUp()

        private fun notUp(): SharePeerAnswer {
            val reason = "this machine's peer routes are not up yet; try again in a moment"
            return SharePeerAnswer(
                HttpStatus.SERVICE_UNAVAILABLE,
                buildJsonObject {
                    put("status", "unavailable")
                    put("reason", reason)
                    put("error", reason)
                },
            )
        }
    }

    /** The first build's record of the machines that joined this one (`share/clients.json` and its lock), which no
     *  part of this build reads: a machine now joins nothing. Removed once, said in the log. */
    private fun forgetJoins() {
        val folder = stateDir.resolve(SHARE_STATE)
        val gone = listOf(CLIENTS_FILE, "$CLIENTS_FILE.lock").filter { name ->
            Cancellables.runCatchingBestEffort { Files.deleteIfExists(folder.resolve(name)) }.getOrElse { failure ->
                log("[share] could not remove the first build's $name: ${SafeFailureText.render(failure)}\n")
                false
            }
        }
        if (gone.isEmpty()) return
        log("[share] removed the first build's record of joined machines: ${gone.joinToString()}\n")
    }
}

// The first LAN-share build's folder under splice's state, and the record of joined machines it kept there.
private const val SHARE_STATE = "share"
private const val CLIENTS_FILE = "clients.json"

/** The heads this machine offers: every head with a launch that serves only on logins it holds. A Claude head that
 *  takes the caller's own login is offered once every login in its pool is one it signed in itself (an added account,
 *  a native place): a node's turn then runs on one of those. While the caller's own sign-in is one of its logins, or
 *  it holds none, it has nothing to offer a machine that holds no login of its own. */
internal class ManagedSharedHeads(
    private val heads: Map<String, ManagedHead>,
    private val topology: Topology,
    private val config: ConfigService,
    override val machine: String,
) : SharedHeads {
    private val launches = SharedLaunches(machine)

    override fun offered(): List<SharedHead> = heads.mapNotNull { (key, head) ->
        val spec = head.launchSpec?.takeIf { !it.gateway.forwardClientAuth || holdsEveryLogin(head) }
            ?: return@mapNotNull null
        Offered(key, topology.heads[key]?.claude?.command ?: key, head, spec)
    }

    /** Every head with a launch, by its key, offered or not: what Claude Desktop's door (desktop-door) chooses its heads
     *  from, by rules of its own. */
    fun every(): Map<String, SharedHead> = heads.mapNotNull { (key, head) ->
        head.launchSpec?.let { key to Offered(key, topology.heads[key]?.claude?.command ?: key, head, it) }
    }.toMap()

    /** Whether [head] holds every login it serves on: it has some, and none is the caller's own sign-in, whose label
     *  no added account may take. */
    private fun holdsEveryLogin(head: ManagedHead): Boolean {
        val logins = head.authSurface.accountPool?.view(null)?.accounts?.map { it.label }.orEmpty()
        return logins.isNotEmpty() && OWN_SIGN_IN_LABEL !in logins
    }

    private inner class Offered(
        override val key: String,
        override val command: String,
        private val head: ManagedHead,
        private val spec: LaunchSpec,
    ) : SharedHead {
        override val port: Int get() = spec.gateway.port

        override val forwardsClientAuth: Boolean get() = spec.gateway.forwardClientAuth

        override fun running(): Boolean = head.head.healthSnapshot().running

        override fun launch(auth: String?, models: String?): SharedLaunchRead =
            launches.of(this, spec.currentFor(head.statusline.catalog), auth, models)

        // A head with no catalog of its own launches every model on its one launch window.
        override fun windows(): Map<String, Long> {
            val catalog = head.statusline.catalog?.live()
            val models = spec.currentFor(catalog)?.models ?: return emptyMap()
            return models.availableModelIds.associateWith { catalog?.contextWindowFor(it) ?: models.contextWindow }
        }

        override fun logins(): List<String> =
            head.authSurface.accountPool?.view(null)?.accounts?.map { it.label }.orEmpty()

        override fun maxRequestBytes(): Int = config.getConfig(key).maxRequestBytes

        override fun requestReadTimeoutMs(): Long = config.getConfig(key).requestReadTimeoutMs
    }
}
