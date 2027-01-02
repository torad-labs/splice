package splice.app.server

import splice.app.control.ManagedHead
import splice.app.share.ManagedSharedHeads
import splice.core.server.GatewayPeers
import splice.core.server.ServedTurnBoard
import splice.core.server.ServerModRoutes
import splice.core.topology.ServerAddress
import splice.core.topology.Topology
import splice.core.util.EnvReader
import splice.core.util.LogSink
import splice.http.listen.AdoptedBootstrap
import splice.server.backup.BackupRun
import splice.server.backup.ServerBackupStore
import splice.server.pool.UpstreamPools
import splice.server.pool.UpstreamStatePoll
import splice.server.profile.ServerMode
import splice.server.profile.ServerReach
import splice.server.profile.ServerRelay
import splice.server.relay.TeamGateway
import splice.share.relay.AuthenticatedRelay
import splice.share.server.ShareMachine
import splice.storage.config.ConfigService
import splice.storage.config.TurnKey
import splice.upstream.codemode.ProcessDispatchers
import splice.upstream.codemode.ProcessWaiter
import java.nio.file.Path
import java.time.Clock

/** Runtime hooks captured at boot and reused when the console starts or restarts the listener. */
internal data class ServerAttachments(
    val heads: Map<String, ManagedHead>,
    val served: ServedTurnBoard,
    val gateway: TeamGateway?,
    val mods: ServerModRoutes?,
    val policyResolver: splice.modeshost.ModePolicyResolver?,
    val lifecycleSource: splice.modeshost.ModeLifecycleSource?,
    val peers: GatewayPeers? = null,
)

/** Assembles one listener against its current topology; the daemon still owns its lifetime and pollers. */
internal class DaemonServerBinding(
    private val config: ConfigService,
    private val turnKey: TurnKey,
    private val log: LogSink,
    private val stateDir: Path,
    private val configDir: Path,
    private val pools: UpstreamPools,
) {
    fun open(
        topology: Topology,
        address: ServerAddress,
        attached: ServerAttachments,
        adopted: AdoptedBootstrap?,
        availability: UpstreamStatePoll?,
    ): ServerMode {
        val upstreams = DaemonServerUpstreams(topology, pools, availability).also { it.open(attached.heads) }
        val offered = ManagedSharedHeads(attached.heads, topology, config, ShareMachine(log).name())
        val folder = stateDir.resolve(SERVER_STATE)
        val env = EnvReader(System::getenv)
        val io = ProcessDispatchers().io()
        val relay = ServerRelay(AuthenticatedRelay(turnKey)::open)
        val reach = ServerReach(relay, attached.served, env, attached.gateway, attached.mods, adopted, attached.peers)
        ServerBackupStore(
            topology.server.backup,
            folder,
            BackupRun(io, Clock.systemUTC(), ProcessWaiter(), log),
        ).restoreIfEmpty(env)
        return ServerMode(topology.server, folder, io, log, upstreams = upstreams)
            .also { mode ->
                mode.nativeChat.policyResolver = attached.policyResolver
                mode.nativeChat.lifecycleSource = attached.lifecycleSource
                mode.open(address, offered, reach, configDir, secret(topology))
            }
    }

    /** The sign-in's client secret from the variable `client_secret_env` names; a variable named and unset is said,
     *  since the identity provider will then refuse every code this server trades. */
    private fun secret(topology: Topology): String? {
        val name = topology.server.signin?.clientSecretEnv?.trim()?.takeIf(String::isNotEmpty) ?: return null
        val value = EnvReader(System::getenv)(name)?.takeIf(String::isNotEmpty)
        if (value == null) log("[server] sign-in: $name is not set, so the identity provider will refuse every code\n")
        return value
    }
}

private const val SERVER_STATE = "server"
