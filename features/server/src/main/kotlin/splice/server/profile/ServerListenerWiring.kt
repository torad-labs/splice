// Builds the team server's HTTP/TLS listener and OIDC sign-in parts from ServerMode's stores.
package splice.server.profile

import kotlinx.coroutines.CoroutineDispatcher
import splice.core.topology.ServerConfig
import splice.core.topology.ServerSignin
import splice.core.util.EnvReader
import splice.core.util.LogSink
import splice.http.RefusalVoice
import splice.server.caller.NativeChatAccess
import splice.server.load.DrainGate
import splice.server.metrics.ServerMetrics
import splice.server.relay.SERVER_ERROR_PREFIX
import splice.server.relay.ServerRequests
import splice.server.relay.UpstreamApi
import splice.server.routes.AdminReads
import splice.server.signin.IdTokens
import splice.server.signin.SigninClient
import splice.server.signin.SigninIssuer
import splice.server.signin.SigninParts
import splice.share.relay.RelayClock
import splice.share.relay.RelaySpeaker
import splice.share.relay.ShareRelay
import splice.share.server.SharedHead
import splice.share.server.SharedHeads
import splice.upstream.Waiter
import java.nio.file.Path
import java.time.Clock

internal data class ListenerStores(
    val keys: ServerKeys,
    val people: ServerPeople,
    val limits: PersonLimits,
    val upstreamApi: UpstreamApi,
    val books: ServerBookkeeping,
    val metrics: ServerMetrics,
    val admin: AdminReads,
)

internal data class ListenerSignins(val cli: SigninParts?, val browser: SigninParts?, val clock: Clock)

internal class ServerListenerWiring(
    private val server: ServerConfig,
    private val stores: ListenerStores,
    private val io: CoroutineDispatcher,
    private val log: LogSink,
    private val clock: Clock,
    private val waiter: Waiter,
) {
    fun build(
        heads: SharedHeads,
        reach: ServerReach,
        configDir: Path,
        signinSecret: String?,
        nativeChat: NativeChatAccess,
    ): ServerListener {
        val speaker = RelaySpeaker(RefusalVoice(SERVER_ERROR_PREFIX), SERVER_LOG_TAG)
        val served = ServedHeads(heads, server)
        stores.metrics.serving(served)
        val parts = ServerParts(
            keys = stores.keys,
            limits = stores.limits,
            heads = served,
            carriers = TurnCarriers(
                ShareRelay(reach.turnKey, heads.machine, log, speaker, RelayClock(waiter)),
                reach.gateway,
            ),
            people = stores.people,
            upstreams = stores.upstreamApi,
            books = stores.books.open(reach, stores.metrics),
        )
        val tls = server.pem(configDir)?.let { PemTls(it).keyStore() }
        val cli = server.signin?.let { signin(it, signinSecret) }
        val browser = browserSignin(cli, reach.env)
        val optional = OptionalRoutes(ListenerSignins(cli, browser, clock), reach.mods, nativeChat)
        val requests = ServerRequests(server, parts, tls != null, stores.admin, io, log, optional)
        return ServerListener(server, tls, parts.limits.load, requests, log, reach.adopted)
    }

    private fun signin(policy: ServerSignin, secret: String?): SigninParts {
        val issuer = SigninIssuer(SigninClient(policy, secret), io, clock)
        return SigninParts(policy, issuer, IdTokens(policy, issuer, clock), DrainGate(stores.limits.load))
    }

    private fun browserSignin(cli: SigninParts?, env: EnvReader): SigninParts? {
        val auth = server.forwardAuth?.takeIf { it.browserOrigin != null } ?: return null
        val clientId = auth.clientId ?: return cli
        val secret = auth.clientSecretEnv?.let { name ->
            requireNotNull(env(name)?.takeIf(String::isNotBlank)) {
                "server.forward_auth.client_secret_env names an unset or empty variable"
            }
        }
        return signin(checkNotNull(cli).signin.copy(clientId = clientId), secret)
    }
}

private const val SERVER_LOG_TAG = "server"

/** Of the heads this machine can offer, the ones `[server] commands` names, by command or by head key. */
internal class ServedHeads(private val all: SharedHeads, private val server: ServerConfig) : SharedHeads {
    override val machine: String get() = all.machine

    override fun offered(): List<SharedHead> = all.offered().filter { server.serves(it.key, it.command) }
}
