// NEW: server mode (docs/specs/server-mode.md, F1 and F2). One daemon's server mode, as the daemon holds it: the keys
// and the people it keeps under `<state>/server`, the operations each door asks of them, the identity provider a team
// member signs in with, and the listener that answers key holders. The daemon builds it when splice.toml has a
// `[server]`, opens it once its heads are up, and closes it first at stop.
package splice.server.profile

import kotlinx.coroutines.CoroutineDispatcher
import splice.core.server.GatewayPeers
import splice.core.server.ServedTurnBoard
import splice.core.server.ServerModRoutes
import splice.core.server.SharedHeads
import splice.core.topology.ServerAddress
import splice.core.topology.ServerConfig
import splice.core.util.EnvReader
import splice.core.util.LogSink
import splice.http.listen.AdoptedBootstrap
import splice.http.relay.HttpTurnRelay
import splice.http.relay.RelaySpeaker
import splice.server.audit.ServerAudit
import splice.server.backup.BackupRun
import splice.server.backup.ServerBackupStore
import splice.server.caller.NativeChatAccess
import splice.server.caller.NativeKeys
import splice.server.load.ServerLoad
import splice.server.metrics.MetricPeople
import splice.server.metrics.ServerMetrics
import splice.server.relay.HeadUpstreams
import splice.server.relay.TeamGateway
import splice.server.relay.UpstreamApi
import splice.server.routes.AdminReads
import splice.server.routes.KeyApi
import splice.server.routes.PersonApi
import splice.server.routes.TeamApi
import splice.upstream.Waiter
import splice.upstream.codemode.ProcessWaiter
import java.nio.file.Path
import java.time.Clock

/** The daemon supplies the authenticated transport; the listener supplies its own voice and clock. */
public fun interface ServerRelay {
    public fun open(machine: String, log: LogSink, speaker: RelaySpeaker, waiter: Waiter): HttpTurnRelay
}

/** How the listener reaches this machine's heads: the relay, and the board they say on how each turn the
 *  listener handed them went (F5); the environment a bucket export's key is read from (F5); the [gateway] that
 *  serves a team's turns at `/door` on the providers, with no head, once the daemon opened it; the [mods] that
 *  answer key holders under `/server/mod/<name>/...`, when the daemon carries modes; and the [peers] a device key
 *  reaches under `/gateway/peers`, when the daemon runs peer routes. */
public data class ServerReach(
    val relay: ServerRelay,
    val served: ServedTurnBoard = ServedTurnBoard(),
    val env: EnvReader = EnvReader { null },
    val gateway: TeamGateway? = null,
    val mods: ServerModRoutes? = null,
    val adopted: AdoptedBootstrap? = null,
    val peers: GatewayPeers? = null,
)

public class ServerMode(
    private val server: ServerConfig,
    /** `<state>/server`, where the keys and the people are kept. A file there that cannot be read throws here. */
    folder: Path,
    /** Blocking work runs here: the two files' writes, a head's launch, the relay's I/O. */
    private val io: CoroutineDispatcher,
    private val log: LogSink,
    /** What time it is, for a key that expires and for the minute a person is counted over. */
    private val clock: Clock = Clock.systemUTC(),
    /** The servers behind this machine's providers (F4); none for a daemon whose providers are each one server. */
    upstreams: HeadUpstreams = object : HeadUpstreams {},
    /** What a kept-alive turn's silences are waited out on (F4, `keepalive_seconds`): the process clock. */
    private val waiter: Waiter = ProcessWaiter(),
) {
    /** Durable state snapshots & on-demand backup (F14). Startup restore runs via [ServerBackupStore.restoreIfEmpty]
     *  before constructing [ServerMode] so fresh disks fail closed before any store reads [folder]. */
    public val backup: ServerBackupStore = ServerBackupStore(server.backup, folder, BackupRun(io, clock, waiter, log))

    private val keys = ServerKeys(folder.resolve(KEYS_FILE), io, clock, keyPrefix = server.keyPrefix)
    private val people = ServerPeople(folder.resolve(PEOPLE_FILE), io)

    /** Every administrative action taken on this server (F16), persisted under `<state>/server/audit.jsonl`. */
    public val audit: ServerAudit = ServerAudit(folder.resolve(AUDIT_FILE), io, clock)

    /** The keys' operations, as the CLI and the control plane ask them. */
    public val keyApi: KeyApi = KeyApi(keys, log, audit, people)

    /** The upstreams as they read now, as the control plane lists them. */
    public val upstreamApi: UpstreamApi = UpstreamApi(upstreams, server.state, clock)

    // Each person's caps, and the server's own beside them with its drain at stop (#791).
    private val limits =
        PersonLimits(server.limits, people, server.teams, clock, ServerLoad(server.limits, upstreamApi, folder))

    /** Each person's settings, as the CLI and the control plane set them. */
    public val personApi: PersonApi = PersonApi(people, log, upstreamApi, server.commands, audit)

    /** Each team's settings, as the CLI and the control plane set them (F12). */
    public val teamApi: TeamApi = TeamApi(people, log, server.commands, audit)

    /** The server's books (F5): its usage ledger and reports, its budgets, and the ledger's export, as the CLI, the
     *  control plane and an admin's key ask them. */
    public val books: ServerBookkeeping =
        ServerBookkeeping(folder, server, people, upstreamApi, BookRun(io, clock, waiter, log), audit)

    /** Each person's traffic, live (F6): what an admin scrapes from the listener and the operator's OTLP export sends. */
    public val metrics: ServerMetrics =
        ServerMetrics(MetricPeople(keys, people, server.teams, limits), clock, server.metricsPrefix)

    @Volatile
    private var listener: ServerListener? = null
    public val nativeKeys: NativeKeys? get() = listener?.nativeKeys
    public val nativeChat: NativeChatAccess = NativeChatAccess()

    private var transfersOwnership = false

    /** Opens the listener on [address], serving the heads of [heads] that `[server] commands` names. [configDir] is
     *  splice.toml's directory, which a relative PEM path is under. Throws when the address cannot be bound or the
     *  PEM files cannot be read. [signinSecret] is the client secret `[server.signin] client_secret_env` names, as
     *  the daemon's environment holds it (F2). */
    public fun open(
        address: ServerAddress,
        heads: SharedHeads,
        reach: ServerReach,
        configDir: Path,
        signinSecret: String? = null,
    ) {
        val admin = AdminReads(books.usageApi, metrics, audit, backup)
        val stores = ListenerStores(keys, people, limits, upstreamApi, books, metrics, admin)
        val opened = ServerListenerWiring(server, stores, io, log, clock, waiter)
            .build(heads, reach, configDir, signinSecret, nativeChat)
        opened.start(address)
        transfersOwnership = reach.adopted?.checkedRetirement == true
        listener = opened
        books.start(reach.env, configDir)
        backup.open(reach.env)
    }

    /** Hand-over step (#885): when serving on an adopted socket, stops accepting new connections (so the next daemon
     *  takes them immediately), closes idle keep-alive connections, flushes key timestamps and stops background jobs,
     *  returning true so [finish] waits out in-flight answers after the daemon lock is released. When self-bound,
     *  closes the listener now so the next daemon can bind the port, returning false. */
    public suspend fun retire(): Boolean {
        val active = listener
        active?.pauseAccepting()
        keys.sealForHandover()
        if (active == null || !active.isAdopted) {
            close()
            return false
        }
        books.stopBackground()
        if (transfersOwnership) {
            people.sealForHandover()
            books.budgetApi.sealForHandover()
        }
        backup.close()
        return true
    }

    /** Waits up to [withinMs] for answers retained across a hand-over to finish writing, then closes the listener and
     *  flushes the books. */
    public suspend fun finish(withinMs: Long) {
        listener?.stop(withinMs)
        listener = null
        books.close()
        backup.close()
    }

    /** Closes the listener and writes when each key was last used, so a restart loses none of it. Set [drain] to false
     *  when cutting a retired listener on forced stop. */
    public suspend fun close(drain: Boolean = true) {
        keys.revocations.shutdown()
        if (drain) listener?.stop() else listener?.stop(drainMs = 0L)
        listener = null
        books.close()
        keys.keepUse(olderThanMs = 0)
        backup.close()
    }
}

private const val KEYS_FILE = "keys.json"
private const val PEOPLE_FILE = "people.json"
private const val AUDIT_FILE = "audit.jsonl"
