// Server mode's HTTP/TLS engine: it binds the team's configured address (including non-loopback) and drains at stop.
package splice.server.profile

import io.ktor.server.application.ApplicationCallPipeline
import io.ktor.server.application.call
import io.ktor.server.application.serverConfig
import io.ktor.server.engine.EmbeddedServer
import io.ktor.server.engine.connector
import io.ktor.server.engine.embeddedServer
import io.ktor.server.engine.sslConnector
import io.ktor.server.netty.Netty
import io.ktor.server.netty.NettyApplicationEngine
import splice.core.topology.ServerAddress
import splice.core.topology.ServerConfig
import splice.core.util.LogSink
import splice.http.listen.AdoptedBootstrap
import splice.http.listen.HttpListenerThreads
import splice.server.caller.NativeKeys
import splice.server.load.ServerLoad
import splice.server.relay.ServerRequests
import java.security.KeyStore
import java.util.concurrent.TimeUnit

internal class ServerListener(
    private val server: ServerConfig,
    private val tls: KeyStore?,
    private val load: ServerLoad,
    private val requests: ServerRequests,
    private val log: LogSink,
    private val adopted: AdoptedBootstrap? = null,
) {
    @Volatile
    private var engine: EmbeddedServer<NettyApplicationEngine, NettyApplicationEngine.Configuration>? = null

    val nativeKeys: NativeKeys get() = requests.nativeKeys

    /** Whether this listener serves on an inherited socket handed over by a socket manager (#885). */
    val isAdopted: Boolean get() = adopted != null

    /** Opens the listener on [address], `[server] listen` as boot read it. */
    fun start(address: ServerAddress) {
        val server = embeddedServer(
            Netty,
            serverConfig { module { intercept(ApplicationCallPipeline.Call) { requests.answer(call) } } },
        ) {
            HttpListenerThreads.configure(this)
            enableHttp2 = false
            if (tls == null) {
                connector {
                    host = address.host
                    port = address.port
                }
            } else {
                sslConnector(tls, PEM_ALIAS, { PEM_PASSWORD.toCharArray() }, { PEM_PASSWORD.toCharArray() }) {
                    host = address.host
                    port = address.port
                }
            }
            // An inherited socket brings its own channel and parent handler (AdoptedBootstrap): the engine serves on
            // the listener the socket manager holds instead of binding the connector above.
            adopted?.let { inherited -> configureBootstrap = { inherited.applyTo(this) } }
            shutdownGracePeriod = SERVER_ENGINE_GRACE_MS
            channelPipelineConfig = { pipeline -> load.answers.watch(pipeline) }
        }
        server.start(wait = false)
        engine = server
        val scheme = if (tls == null) "http" else "https"
        val commands = this.server.commands.joinToString(", ")
        log("[server] serving $commands to key holders on $scheme://${address.host}:${address.port}\n")
    }

    /** Stops accepting new connections on the adopted socket so the next daemon accepts them, closes idle keep-alive
     *  connections so clients reconnect to the next daemon, and refuses any further request on already-open
     *  connections while in-flight answers keep streaming (#885). */
    fun pauseAccepting() {
        load.retire()
        requests.endHeldStreams()
        adopted?.pauseAccepting()
        load.answers.closeIdleConnections()
    }

    /** Drains, then closes the listener: new turns are refused and `/health` says draining from now, and the answers
     *  in flight, the turns' among them, are given up to [drainMs] (defaulting to `[server] drain_seconds`) to reach
     *  their clients before the listener closes (#791, #885). */
    suspend fun stop(drainMs: Long = TimeUnit.SECONDS.toMillis(server.drainSeconds.toLong())) {
        val engine = engine ?: return
        load.refuseNew()
        requests.endHeldStreams()
        // Only a handover pauses accepts early. During an ordinary stop the listener still answers identity checks.
        if (!load.answers.written(maxOf(drainMs, SERVER_STOP_GRACE_MS)) && drainMs > 0) {
            val left = load.answers.unwritten()
            val turns = load.inflight()
            log("[server] stop: $left answer(s) still unwritten after the drain, $turns of them turns; they are cut\n")
        }
        engine.stop(SERVER_ENGINE_GRACE_MS, SERVER_STOP_TIMEOUT_MS)
        load.retryReleasedPlaces()
        this.engine = null
    }
}

// why: a stop lets requests already in the listener finish for a second before it closes; a relayed turn still
// streaming is cut, and its client's Claude Code retries it as it retries any cut turn. The listener waits that second
// itself (AnswersInFlight): the engine's own grace keeps no connection open, since an event loop that shuts down closes
// its connections before it runs the writes queued on it.
private const val SERVER_STOP_GRACE_MS = 1_000L

// why: that engine grace only idles once the answers are written, so it is as short as the control plane's.
private const val SERVER_ENGINE_GRACE_MS = 100L

// why: the most a daemon stop waits on this listener in all, so a relay stuck on a head cannot hold up a restart.
private const val SERVER_STOP_TIMEOUT_MS = 5_000L
