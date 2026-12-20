// PORT-OF: splice/spi/UpstreamClient.kt (Transport.defaultClient, CONNECT_TIMEOUT_MS, nodelayLogged) @ 3879c4c — the ONE HttpClient construction in the tree; the timeouts are the original's, the ENGINE changed in V4-141 (below).
//
// The ONE HttpClient construction in the tree (HD-25). Was UpstreamClient.Transport.defaultClient;
// only the receiver moved, and UpstreamClient's `client` constructor default still calls it.
//
// V4-141: the engine is OkHttp, not the JDK HttpClient, for ONE reason — it hands us the socket.
// The JDK client exposes no socket options (JDK-8338681), so its upstream sockets carried no TCP
// keepalive and a half-open connection read as healthy for the whole turn cap; KeepaliveSocketFactory
// arms every socket before it connects. The swap's own cost is named and paid here rather than
// discovered in production: OkHttp is BLOCKING and its Dispatcher caps FIVE requests
// per host by default, which would serialise every concurrent turn against one provider behind five
// sockets — a worse outage than the reaps keepalive exists to end. So the Dispatcher runs on a
// virtual-thread executor at UPSTREAM_MAX_REQUESTS, and that number is PINNED by a test. The SECOND
// cost is the one the load test found (2026-09-20, first run of the swap: 1000 turns, peak 96 held
// at the mock, ZERO live at the client): ktor's OkHttp engine bridges each response body to a channel
// with a BLOCKING `source.read` on the ENGINE's dispatcher, which defaults to Dispatchers.IO (64
// threads). Ninety-six held streams pinned all 64, and the head's own pipeline — which also runs on
// IO — could no longer forward the delta it had already received: a deadlock at exactly the ramp
// width. So the engine dispatcher is the same virtual-thread executor, and a held stream blocks a
// virtual thread that costs nothing to park.
//
// Transport lessons from Grok Build / Codex CLI that this file is the home of:
//   - shorter keepAlive than upstream idle so we don't reuse LB-killed sockets
//   - HTTP/1.1 only, one stream per connection, so a cancelled SSE cannot poison siblings
// The failure CLASSIFICATION half of the old Transport lives in TransportFailures.kt; the G5
// re-issue interlock that used to sit beside it went to RetryPolicy.kt, where its three loop-budget
// facts are.
package splice.upstream.transport

import io.ktor.client.HttpClient
import io.ktor.client.engine.okhttp.OkHttp
import io.ktor.client.plugins.HttpTimeout
import kotlinx.coroutines.asCoroutineDispatcher
import okhttp3.ConnectionPool
import okhttp3.Dispatcher
import okhttp3.Protocol
import splice.core.util.LogSink
import splice.upstream.ProviderProbe
import splice.upstream.RetryBackoff
import splice.upstream.Waiter
import splice.upstream.observability.UpstreamHttpRuntime
import splice.upstream.observability.UpstreamHttpRuntimeSource
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicBoolean
import javax.net.ssl.X509TrustManager

/** [trust]: custom-provider (cp-tls), whom a provider's certificate may be signed by (TrustRoots); null keeps the
 *  platform's. */
public class UpstreamTransport(private val trust: X509TrustManager? = null) {
    public fun defaultClient(
        totalTimeoutMs: Long,
        log: LogSink = LogSink {},
        noDelayGuard: AtomicBoolean = nodelayLogged,
        // V4-272: how long the upstream may take none of a request's bytes before the request is cut
        // (RequestWriteBound; V4-289: none it ACKNOWLEDGES). The head passes its firstByteTimeout; the
        // default keeps the whole-turn cap, as before the row.
        requestWriteTimeoutMs: Long = totalTimeoutMs,
        // Read at each request when the caller has a live answer; else [requestWriteTimeoutMs] for the client's life.
        requestWriteBound: WriteBoundMs? = null,
    ): HttpClient = client(
        totalTimeoutMs,
        log,
        noDelayGuard,
        requestWriteBound ?: WriteBoundMs { requestWriteTimeoutMs },
        UpstreamSockets(trust = trust),
    )

    /** [defaultClient] over [sockets], whose TLS trust and send buffer a test sets (V4-289). */
    internal fun client(
        totalTimeoutMs: Long,
        log: LogSink,
        noDelayGuard: AtomicBoolean,
        writeBound: WriteBoundMs,
        sockets: UpstreamSockets,
    ): HttpClient {
        // macOS keeps no /proc table; its netstat lists the same unacknowledged bytes (MacNetstat).
        val queues = sockets.queues ?: when {
            System.getProperty("os.name").orEmpty().startsWith("Mac") -> MacNetstat(log)
            else -> ProcNetTcp(log)
        }
        if (noDelayGuard.compareAndSet(false, true)) {
            log(
                "[upstream] tcp_nodelay(client)=set keepalive(client)=${KEEPALIVE_IDLE_S}s/" +
                    "${KEEPALIVE_INTERVAL_S}s/x$KEEPALIVE_PROBES: every upstream socket is armed by " +
                    "KeepaliveSocketFactory before it connects (V4-141); ${writeBoundLine(queues)}\n",
            )
        }
        // Built ONCE per client, outside the config block: ktor's OkHttp engine re-runs that block
        // for every distinct timeout configuration it caches a client for, and a Dispatcher created
        // inside it would give each cached client its own executor and its own per-host budget.
        val threads = upstreamThreads()
        val dispatcher = upstreamDispatcher(threads)
        // V4-289: this client's own pool, not the one every ktor OkHttp client shares through its prototype,
        // so a stall evicts only this head's idle connections, and the retry dials a new one.
        val pool = ConnectionPool()
        val ledger = SocketLedger()
        val factory = sockets.factory
            ?: KeepaliveSocketFactory(ledger = ledger, sendBufferBytes = sockets.sendBufferBytes)
        val bound = RequestWriteBound(writeBound, pool, ledger, queues)
        val timing = UpstreamTimingBridge()
        val bodies = UpstreamBodyBridge()
        return HttpClient(OkHttp) {
            install(HttpTimeout) {
                connectTimeoutMillis = CONNECT_TIMEOUT_MS
                // The watchdog owns the renewable protocol-progress deadline. A whole-request
                // timeout would still kill a progressing SSE stream solely for elapsed wall time.
                // Under OkHttp this bounds each blocked read, including the wait for headers.
                socketTimeoutMillis = totalTimeoutMs
            }
            engine {
                // The engine's own dispatcher, where every response body is read with a blocking
                // `source.read` for as long as the stream is held: virtual, never Dispatchers.IO.
                this.dispatcher = threads.asCoroutineDispatcher()
                config {
                    // HTTP/1.1 only — parity with the CIO and JDK lineages (undici allowH2:false):
                    // one stream per connection, cancel-safe; the app-level retry loop already
                    // owns connect retries. The JDK engine this replaced was chosen over ktor CIO
                    // because CIO's socket writer busy-spun on a non-writable upstream socket
                    // (macOS/kqueue, 2026-07-18); OkHttp blocks a virtual thread per call instead,
                    // and the 1000-stream load test is the gate that says it scales.
                    protocols(listOf(Protocol.HTTP_1_1))
                    // FAST FALLBACK OFF (V4-307). OkHttp's happy-eyeballs connect runs each attempt as a
                    // task on its process-wide TaskRunner, whose threads start on demand, and
                    // TaskRunner.startAnotherThread counts a start before making it, with no recovery if
                    // the start is refused (okhttp 5.3.2, and master; okhttp #7389). One refused start
                    // ("unable to create native thread") left the count ahead for good: no connect ran
                    // again in the process, and every later new connection hung to the turn cap
                    // (UpstreamClientThreadRefusalTest). Off, a connect runs inline on the call's own
                    // thread. It costs nothing here: fast fallback is also the only thing that puts IPv6
                    // addresses first (RouteSelector), splice sets no Dns and no
                    // java.net.preferIPv6Addresses, and the JVM's own order is IPv4 first, so a broken
                    // IPv6 route is never dialled ahead of a working IPv4 one.
                    fastFallback(false)
                    socketFactory(factory)
                    sockets.trust?.let { trust -> sslSocketFactory(sockets.tlsFactory(trust), trust) }
                    dispatcher(dispatcher)
                    connectionPool(pool)
                    // V4-307: first, so a thread refused anywhere below is placed before or after the send.
                    eventListenerFactory(timing)
                    addInterceptor(timing)
                    // Before RequestSendState, so the body it marks is the segmented one the exchange writes.
                    addInterceptor(bodies)
                    addInterceptor(RequestSendState())
                    addInterceptor(bound.untimedWrite)
                    addNetworkInterceptor(bound)
                    addNetworkInterceptor(UpstreamWireTiming())
                }
            }
        }.also {
            attachObservers(it, timing, bodies, pool, dispatcher)
        }
    }

    private fun attachObservers(
        client: HttpClient,
        timing: UpstreamTimingBridge,
        bodies: UpstreamBodyBridge,
        pool: ConnectionPool,
        dispatcher: Dispatcher,
    ) {
        client.attributes.put(upstreamTimingBridgeKey, timing)
        client.attributes.put(upstreamBodyBridgeKey, bodies)
        client.attributes.put(UpstreamHttpRuntime.key, UpstreamHttpRuntimeSource(pool, dispatcher))
    }

    /** V4-289: what the once-per-process line says about the request-write bound on this system. V4-292: a
     *  table present but unreadable reads as none, so the line names the degraded mode for it too. */
    private fun writeBoundLine(queues: SendQueues): String = if (queues.read() != null) {
        "a request the upstream stops acknowledging is cut at the head's firstByteTimeout (V4-289)"
    } else if (queues is MacNetstat) {
        "netstat cannot list TCP send queues here, so only a write waiting in the kernel is cut at " +
            "firstByteTimeout, and a request that fits in the socket buffers waits for the turn cap"
    } else {
        "the kernel's send-queue table (/proc/net/tcp) cannot be read here, so only a write waiting in the " +
            "kernel is cut at firstByteTimeout, and a request that fits in the socket buffers waits for the " +
            "turn cap (V4-289, V4-292)"
    }

    /** The one thread source under the upstream client — OkHttp's calls AND ktor's body readers —
     *  and it is virtual because both block a thread per held stream. Internal so a test can pin
     *  the kind: on platform threads the same code is a thread-per-stream daemon. */
    internal fun upstreamThreads(): ExecutorService = Executors.newVirtualThreadPerTaskExecutor()

    /** OkHttp's call scheduler, sized for the daemon rather than for a browser: the default
     *  Dispatcher runs 64 calls in flight and FIVE per host, and every turn the daemon serves is a
     *  call to one of two or three hosts. Internal so a test can pin both numbers. */
    internal fun upstreamDispatcher(threads: ExecutorService = upstreamThreads()): Dispatcher =
        Dispatcher(threads).apply {
            maxRequests = UPSTREAM_MAX_REQUESTS
            maxRequestsPerHost = UPSTREAM_MAX_REQUESTS
        }

    /** Exponential backoff, jittered ±[jitterPct]% (codex shape — synchronized retry herds re-collide
     *  without it), capped at [capMs]; a server Retry-After rides in as a FLOOR via minDelayMs (G3).
     *  Sleeps through [waiter] so a test can replace the WAIT without re-authoring the CURVE. The
     *  base/cap/jitter are the generic bounded curve an unpredicted failure falls onto (V4-110). */
    public fun defaultBackoff(
        waiter: Waiter,
        baseMs: Long = DEFAULT_BACKOFF_BASE_MS,
        capMs: Long = DEFAULT_BACKOFF_CAP_MS,
        jitterPct: Int = DEFAULT_JITTER_PCT,
    ): RetryBackoff = UpstreamBackoff(waiter, baseMs, capMs, jitterPct).backoff()

    /** [defaultBackoff] over a curve read at every sleep, so a widened cap or base governs the next attempt. */
    public fun liveBackoff(waiter: Waiter, curve: LiveRetryCurve): RetryBackoff =
        LiveUpstreamBackoff(waiter, curve).backoff()

    public fun reachabilityProbe(
        url: String,
        timeoutMs: Long = REACHABILITY_PROBE_TIMEOUT_MS,
    ): ProviderProbe = ReachabilityProbe(timeoutMs).reachable(url)
}

// G11: a blackholed/dead address must fail fast into the existing transport-retry loop
// (isRetryableTransport) instead of stalling to the OS SYN timeout x maxRetries. Decoupled
// from the total cap, which bounds the whole call and each read (socketTimeoutMillis), not TCP
// connect.
private const val CONNECT_TIMEOUT_MS = 10_000L

// V4-125: how long the out-of-band probe waits before giving up. Short on purpose — it runs while a
// round is parked past its idle tier, so a long probe would delay the very decision it exists to
// inform; and a timeout is treated as inconclusive rather than as death, so being impatient here
// costs nothing but a poll.
//
// NAMED FOR ITS CALLER, not for "a probe" (2026-09-18). This was PROBE_TIMEOUT_MS, which made it the
// FIFTH file to spell that name and tripped const-single-source's collision ratchet against a
// recorded baseline of four. The four are not one number copied around — they are 400 in
// DaemonLock, 400 in DaemonHealth, 400 in ControlPlaneClient and 5_000 in TurnPathProbeLoop — so the
// hazard the ratchet is naming is real and is about READING, not linking: five private consts cannot
// collide at the language level, but a reader who has seen PROBE_TIMEOUT_MS twice assumes the third
// is the same number, and here it would be wrong by 7.5x. Unifying them would be worse than the
// disease, since these are four unrelated probes with genuinely different budgets. So the growth is
// removed by giving this one the name of the single function that reads it.

// The port a provider URL without an explicit one means. Tencent/Anthropic-style upstreams are all
// https, and the probe is a TCP connect, so the scheme only decides this number.

// The same, for an http:// upstream with no port (a gateway on the LAN): dialing 443 there is refused, which the
// probe reads as a dead path and ends a model that is thinking in silence on a live one.

// V4-100: these five numbers are the single source, which is the point rather than a widening.
// UpstreamClient next door re-typed them as its own private consts, because it budgets a curve
// before sleeping it and could not read these; a re-typed number is one that can drift, and the
// drift would be silent in exactly the wrong direction — UpstreamClient would approve a wait the
// curve then exceeds. It reads THESE now, so the budget check and the sleep read one number.
//
// V4-122 item 9: INTERNAL, which is that same single-sourcing seen from the other side. The one
// reader is UpstreamClient in THIS module, so `public` declared a surface no other module consumes —
// exactly what checks/public-surface.py reds as unjustified, and the first remedy it names is this
// one. Narrowing was checked before it was made: the only match for any of the five outside
// :upstream is HostedServer.kt's own private BACKOFF_BASE_MS = 5_000L, a different declaration
// with a different value, so no consumer is cut off. Single-sourcing is untouched either way.
//
// V4-210 read the generic curve's three from the retryBackoff* knobs' defaults; those knobs retired in 0.4.0
// (failure-handling slice 4), so the numbers are consts here again: 200 ms, doubling to a 10 s cap, ±10% jitter, the
// curve an unpredicted failure fell onto. RetryEngine now names every wait from what failed (RetryBudgets).
// why: the generic curve's first wait, which each later attempt doubles.
internal const val DEFAULT_BACKOFF_BASE_MS: Long = 200L

// why: the generic curve's ceiling, so a long run of failures never waits past 10 s between two of them.
internal const val DEFAULT_BACKOFF_CAP_MS: Long = 10_000L

// why: ±10% around each wait, so many clients that failed together do not all retry in the same instant.
internal const val DEFAULT_JITTER_PCT: Int = 10

// V4-141: the in-flight ceiling for OkHttp's Dispatcher, total and per host — the same number the
// load test drives (1000 streams against one mock host), with headroom. It replaces a default of 5
// per host that no test would have caught short of the load test, which is why it is pinned.
internal const val UPSTREAM_MAX_REQUESTS: Int = 4096

// G26 (closed by V4-141): under the JDK engine TCP_NODELAY was UNVERIFIABLE — java.net.http.HttpClient
// exposes no socket API (JDK-8338681) — so this logged that fact once per JVM instead of pretending.
// KeepaliveSocketFactory now SETS it, with the keepalive timings, on every socket before it connects,
// and the once-per-JVM line reports what is set rather than what cannot be read. Still a JVM-wide
// guard so N heads sharing one daemon log it once, not N times each time a head is assembled;
// injectable like the backoff seams above (and UpstreamClient's clock seam), so a test can pin its
// own guard instead of sharing process-wide state with every other direct defaultClient() caller
// (UpstreamClientConnectTimeoutTest calls it too, for its own real-socket connect-timeout probe).
// FILE SCOPE ON PURPOSE: the guard is JVM-wide BY CONTRACT — as an UpstreamTransport field, every
// `UpstreamTransport()` would carry a fresh guard and the once-per-JVM log would fire per client.
private val nodelayLogged = AtomicBoolean(false)
