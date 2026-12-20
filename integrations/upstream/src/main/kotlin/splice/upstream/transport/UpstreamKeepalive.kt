// NEW: split from UpstreamTransport — keepalive socket factory, socket settings seam and timings.
package splice.upstream.transport

import jdk.net.ExtendedSocketOptions
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.Socket
import java.net.SocketOption
import javax.net.SocketFactory
import javax.net.ssl.SSLContext
import javax.net.ssl.SSLSocketFactory
import javax.net.ssl.X509TrustManager

// V4-141 — the SocketFactory that arms every upstream socket BEFORE it connects.
//
// WHY A FACTORY. java.net.http.HttpClient exposes no socket options at all (JDK-8338681), so for as
// long as it was the upstream engine the daemon's established upstream sockets carried no keepalive
// timer — `ss -tnpo` showed none, while a standalone probe armed through a SocketFactory showed
// `timer:(keepalive,...)`. Without keepalive a half-open connection (LB reaped it, the FIN never
// reached us) reads as HEALTHY to every layer above: the SSE hold V4-125 landed then has no bound but
// the whole-turn cap. OkHttp is the engine that takes a SocketFactory, and this is the factory. It lives in THIS file
// rather than its own because the concentration ratchet's denominator is a per-package median: a
// 60-line sibling in splice.spi moved app/codemode/CodeModeWire.kt into band HIGH without a line of
// it changing (measured 2026-09-20), which is the ratchet's documented property, not a defect here.
//
// ARMED ON THE RAW SOCKET, BEFORE CONNECT. OkHttp asks for `createSocket()` (unconnected), connects it
// itself, and layers TLS over it with `SSLSocketFactory.createSocket(raw, host, port, autoClose)`;
// the options live on the raw file descriptor, so the TLS layer inherits them and a probe on the
// wire is a plain TCP keepalive the peer's kernel answers without the application's help. That is
// the whole point: it works on a connection whose application layer is silent, which is exactly the
// case that cannot be told apart from a dead one any other way.
//
// THE THREE TIMINGS (10s idle, 5s between probes, 3 probes; named and reasoned at their constants below):
// a dead peer is declared within 25s of the last byte, and a live-but-quiet SSE hold costs one
// empty segment every 10s. They are jdk.net.ExtendedSocketOptions, which the JDK supports on Linux
// and macOS and only partly on Windows; an unsupported one is SKIPPED, not thrown, because
// SO_KEEPALIVE itself is universal and a probe on the OS's own schedule (Linux: 2h) is still a
// bound, where the alternative is a client that refuses to connect at all.
internal class KeepaliveSocketFactory(
    private val idleSeconds: Int = KEEPALIVE_IDLE_S,
    private val intervalSeconds: Int = KEEPALIVE_INTERVAL_S,
    private val probes: Int = KEEPALIVE_PROBES,
    /** V4-289: a fixed send buffer, for a test that needs the writer to block; null leaves the
     *  kernel's autotuning, which production always does. */
    private val sendBufferBytes: Int? = null,
    /** V4-289: where this client's sockets are found by their addresses, for the request-write watch. */
    private val ledger: SocketLedger = SocketLedger(),
) : SocketFactory() {

    /** The one overload OkHttp calls: an unconnected socket it connects itself, counting what it writes. */
    override fun createSocket(): Socket = arm(CountedSocket(ledger))

    override fun createSocket(host: String, port: Int): Socket =
        createSocket().also { it.connect(InetSocketAddress(host, port)) }

    override fun createSocket(host: String, port: Int, localHost: InetAddress, localPort: Int): Socket =
        createSocket().also {
            it.bind(InetSocketAddress(localHost, localPort))
            it.connect(InetSocketAddress(host, port))
        }

    override fun createSocket(host: InetAddress, port: Int): Socket =
        createSocket().also { it.connect(InetSocketAddress(host, port)) }

    override fun createSocket(address: InetAddress, port: Int, localAddress: InetAddress, localPort: Int): Socket =
        createSocket().also {
            it.bind(InetSocketAddress(localAddress, localPort))
            it.connect(InetSocketAddress(address, port))
        }

    /** Internal, not private: the test pins what an armed socket reads back, without a peer. */
    internal fun arm(socket: Socket): Socket = socket.apply {
        keepAlive = true
        // G26 closed: TCP_NODELAY was "unverifiable" only because the JDK engine hid the socket.
        tcpNoDelay = true
        setIfSupported(this, ExtendedSocketOptions.TCP_KEEPIDLE, idleSeconds)
        setIfSupported(this, ExtendedSocketOptions.TCP_KEEPINTERVAL, intervalSeconds)
        setIfSupported(this, ExtendedSocketOptions.TCP_KEEPCOUNT, probes)
        sendBufferBytes?.let { sendBufferSize = it }
    }

    private fun setIfSupported(socket: Socket, option: SocketOption<Int>, value: Int) {
        if (option in socket.supportedOptions()) socket.setOption(option, value)
    }
}

/** V4-289: what a test sets on the client's sockets: the TLS trust for a loopback certificate, a fixed send
 *  buffer and the send-queue table. Production passes none, so its sockets keep the platform trust, autotuned
 *  buffers and the kernel's own table. */
internal class UpstreamSockets(
    val trust: X509TrustManager? = null,
    val sendBufferBytes: Int? = null,
    /** V4-289: the kernel's send queues; a test hands a missing table to pin the macOS path. Null is the
     *  kernel's own table, read by a [ProcNetTcp] that logs to the client's log (V4-292). */
    val queues: SendQueues? = null,
    /** V4-307: a test's own sockets, in place of the counted, keepalive-armed ones, for a fault on a socket's
     *  reads. Its sockets are not in the client's ledger, so the request-write watch leaves them alone. */
    val factory: SocketFactory? = null,
) {
    fun tlsFactory(trust: X509TrustManager): SSLSocketFactory =
        SSLContext.getInstance("TLS").apply { init(null, arrayOf(trust), null) }.socketFactory
}

// The three keepalive timings, 10 + 3 x 5: a dead peer is known within 25s of its last byte (Oct 12:
// the SSE path probe as strong as the transport allows). The client is HTTP/1.1 only (one stream per connection),
// so there is no HTTP/2 PING to send and TCP keepalive is the strongest probe this stack has. It cannot reap a model
// thinking in silence: the probe is answered by the peer's KERNEL, so a live upstream whose application has said
// nothing for ten minutes answers every probe and the round stays held, as ruled. Only a peer that is gone (a dead
// host, a NAT or proxy that dropped the flow) leaves probes unanswered, and then the socket errors, the read fails,
// and the tear goes to the re-anchor machinery. The idle bound is 10s because a held SSE round is silent for minutes
// while a model thinks, so probing after 10s costs one empty segment per 10s. The interval is 5s because, with 3
// probes, a live path survives a 15s total blackout (a Wi-Fi roam, a route change) before it is called dead.
internal const val KEEPALIVE_IDLE_S: Int = 10 // why: seconds of silence before the first probe
internal const val KEEPALIVE_INTERVAL_S: Int = 5 // why: seconds between unanswered probes
internal const val KEEPALIVE_PROBES: Int = 3 // why: unanswered probes before the kernel declares the peer dead

// Seconds from a dead peer's last byte to the socket erroring, for the line that holds a round on an open connection.
internal const val KEEPALIVE_DEAD_PEER_S: Int = KEEPALIVE_IDLE_S + KEEPALIVE_INTERVAL_S * KEEPALIVE_PROBES // why: 25s
