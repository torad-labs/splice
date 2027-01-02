// The daemon's part of a command another machine serves (`[remote.<command>]`): its launch, which the launch service
// asks when no head here has the name. The listener that offered this machine's own door to other machines without a
// key (`[share]`) is removed with share mode; another machine now presents a key to the server listener
// (DaemonServer).
package splice.app.share

import splice.accounts.OWN_SIGN_IN_LABEL
import splice.app.control.ManagedHead
import splice.client.ClaudePolicy
import splice.core.process.LaunchMarker
import splice.core.server.SharedHead
import splice.core.server.SharedHeads
import splice.core.server.SharedLaunchRead
import splice.core.topology.Topology
import splice.launch.LaunchSpec
import splice.launch.RemoteCommands
import splice.share.client.DoorMark
import splice.share.client.RemoteLaunches
import splice.share.client.RemoteTrees
import splice.share.server.ServerLogins
import splice.share.server.SharedLaunches
import splice.storage.config.ConfigService
import splice.storage.config.StatePaths
import splice.upstream.codemode.ProcessDispatchers
import java.nio.file.Path

internal class DaemonRemotes(
    private val topology: Topology,
    /** splice's state folder, which holds the keys this machine was given by the servers it launches on. */
    stateDir: Path,
) {
    /** What `splice login <server>` keeps of the servers a command here launches on with a key (server mode, F2). */
    private val logins = ServerLogins(StatePaths(baseOverride = stateDir).serverLoginsDir)

    /** The commands this machine runs on another's heads, launched from [trees] under [policy]. */
    fun remotes(trees: RemoteTrees, policy: ClaudePolicy): RemoteCommands {
        val mark = DoorMark(LaunchMarker.here, LaunchMarker.SPLICE_LAUNCH_KEY)
        return RemoteLaunches(topology.remote, trees, policy, ProcessDispatchers().io(), logins, mark)
    }
}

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
