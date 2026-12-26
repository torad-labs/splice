// NEW: V4-272 — a request the upstream stops taking is cut at the head's firstByteTimeout, named,
// and retried on a fresh connection; a request fully written whose headers are late is not cut.
// Live (film home, 2026-09-26, train 28's jar): a turn sat 264 s in the gate's connect phase with
// 195,768 bytes in its upstream socket's send queue after a wifi stall, and daemon.log said nothing
// until the client was interrupted. Nothing bounded the request's write short of the whole turn cap:
// the idle watchdog is armed only after a 2xx, and OkHttp's write timeout was the cap itself.
// Real sockets, because the stall is the kernel's: a peer that stops reading fills its small receive
// window and then the client's send buffer (4 MB at most on Linux, tcp_wmem), and the next write
// blocks. The 16 MB body is larger than both.
//
// V4-289 (review of V4-272): the same cut for a request that FITS in those buffers (its write returns
// and the stall is in the kernel's queue), over TLS (where OkHttp's own write timeout wedged its
// watchdog thread on the TLS record lock), onto a new connection rather than another stale pooled
// one, and never for a request the upstream keeps taking, however slowly.
package splice.upstream.transport

import io.ktor.client.request.post
import io.ktor.client.request.setBody
import io.ktor.http.content.OutgoingContent
import io.ktor.utils.io.ByteWriteChannel
import io.ktor.utils.io.writeFully
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.condition.EnabledOnOs
import org.junit.jupiter.api.condition.OS
import org.junit.jupiter.api.io.TempDir
import splice.core.util.HandledFailures
import splice.core.util.LogSink
import splice.upstream.RetryNotice
import splice.upstream.failure.Replies
import splice.upstream.retry.UNREACHABLE_FIRST_WAIT_MS
import java.io.BufferedInputStream
import java.io.InputStream
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.ServerSocket
import java.net.Socket
import java.nio.file.Files
import java.nio.file.Path
import java.security.KeyStore
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.SynchronousQueue
import java.util.concurrent.ThreadPoolExecutor
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong
import javax.net.ssl.KeyManagerFactory
import javax.net.ssl.SSLContext
import javax.net.ssl.SSLSocket
import javax.net.ssl.TrustManagerFactory
import javax.net.ssl.X509TrustManager
import kotlin.concurrent.thread
import splice.upstream.testing.OpenAiTestReplies as OpenAiReplies

/** The head's firstByteTimeout in this rig: how long a write may take none of the request. */
private const val WRITE_TIMEOUT_MS = 1_000L

/** A cut that never comes is a hang; the bound is generous so a loaded host cannot read as one. */
private const val HANG_BOUND_MS = 15_000L

/** The whole-turn cap, which bounded the stalled write before this row. */
private const val TOTAL_MS = 12_000L

/** How long the warm-up requests hold their answers, so each opens its own pooled connection. */
private const val WARM_MS = 300L

/** How long the TLS stall runs before the second connection starts: past its write timeout. */
private const val HOLD_MS = 3 * WRITE_TIMEOUT_MS / 2

private const val SMALL_WINDOW = 4096

/** V4-307: the upstream's serve threads, all started with it; the pooled-retry arm opens the most, three. */
private const val SERVE_THREADS = 4
private val BIG_BODY = "{\"pad\":\"" + "x".repeat(16 shl 20) + "\"}"

/** V4-289: a request that fits in the kernel's buffers, so its write returns before the upstream has it. */
private val BUFFERED_BODY = "{\"pad\":\"" + "x".repeat(200 shl 10) + "\"}"

/** The start of a request sent in two parts, and how much the upstream takes of the whole: more than the start. */
private const val START_BYTES = 32 shl 10
private const val TAKEN_BYTES = 2 * START_BYTES

/** V4-289: a link slower than 64 KiB per write timeout, read [SLOW_CHUNK] bytes every [SLOW_PAUSE_MS]. */
private val SLOW_BODY = "{\"pad\":\"" + "x".repeat(192 shl 10) + "\"}"
private const val SLOW_CHUNK = 4096
private const val SLOW_PAUSE_MS = 125L

/** The write bound for the two arms that must NOT be cut: the watch cuts after this long with no byte taken, so a
 *  host that starves the test upstream's reader for a second (a loaded build) is not a stall at this bound. */
private const val LOAD_TOLERANT_WRITE_TIMEOUT_MS = 5_000L

/** A prefill past [LOAD_TOLERANT_WRITE_TIMEOUT_MS], and a turn cap that outlasts it. */
private const val LONG_PREFILL_MS = LOAD_TOLERANT_WRITE_TIMEOUT_MS + 1_000L
private const val LONG_TOTAL_MS = 30_000L

/** A fixed client send buffer, so the slow link blocks the writer instead of vanishing into autotuning. */
private const val SLOW_SEND_BUFFER = 64 * 1024

/** A turn cap short enough to wait out, for the request the watch must not guess at. */
private const val SHORT_TOTAL_MS = 4 * WRITE_TIMEOUT_MS

/** A turn's wait that holds RetryEngine's first wait for a path that broke (1 s) and not its second (2 s): two sends. */
private const val ONE_WAIT_MS = 1_500L

class UpstreamClientWriteStallTest(@TempDir tmp: Path) {

    private val upstreams = mutableListOf<Upstream>()
    private val loopback = LoopbackTls(tmp)

    @AfterEach
    fun close() {
        upstreams.forEach(Upstream::close)
    }

    private fun upstream(vararg first: Serving, then: Serving, tls: Boolean = false): Upstream =
        Upstream(first.toList(), then, if (tls) loopback.server else null).also(upstreams::add)

    @Test
    fun `a request the upstream never reads is cut at the write timeout, named, and retried on a fresh connection`() {
        assertCutAndRetried(upstream(then = Serving.Reads(0)), BIG_BODY)
    }

    // firstByteTimeoutMs is live: the client is built while the bound is a minute, the operator then sets it to the
    // rig's write timeout, and the very next request is cut at that, not at the minute the client was built with.
    @Test
    fun `a write bound changed after the client was built cuts the next request at the new bound`() {
        val bound = AtomicLong(LONG_TOTAL_MS)
        val client = client(totalMs = TOTAL_MS, writeBound = WriteBoundMs { bound.get() })
        bound.set(WRITE_TIMEOUT_MS)
        val upstream = upstream(then = Serving.Reads(0))
        val started = System.nanoTime()

        val thrown = runCatching {
            runBlocking { client.posted(context(upstream), BIG_BODY) { "ok" } }
        }.exceptionOrNull()

        val elapsedMs = (System.nanoTime() - started) / 1_000_000
        assertTrue(stalled(thrown), "the failure is named a stalled write: $thrown")
        assertTrue(elapsedMs < TOTAL_MS / 2, "cut at the ${WRITE_TIMEOUT_MS}ms the operator set: ${elapsedMs}ms")
    }

    @Test
    fun `a request the upstream stops reading partway is cut the same way`() {
        assertCutAndRetried(upstream(then = Serving.Reads(256 * 1024)), BIG_BODY)
    }

    @Test
    fun `a request fully written whose headers come after the write timeout is not cut`() {
        val upstream = upstream(then = Serving.Answers(LONG_PREFILL_MS))
        val retries = CopyOnWriteArrayList<String>()
        val started = System.nanoTime()
        val client = client(totalMs = LONG_TOTAL_MS, writeTimeoutMs = LOAD_TOLERANT_WRITE_TIMEOUT_MS)

        val answer = runBlocking { client.posted(context(upstream, retries), BIG_BODY) { "ok" } }

        val elapsedMs = (System.nanoTime() - started) / 1_000_000
        assertEquals("ok", answer)
        assertTrue(elapsedMs >= LONG_PREFILL_MS, "the headers came after the write timeout: ${elapsedMs}ms")
        assertEquals(1, upstream.accepted.get(), "one connection: nothing was cut")
        assertTrue(retries.isEmpty(), "no retry: $retries")
    }

    // V4-289 (1): the write returns once the body is in the kernel, and the header wait ran on the turn cap.
    // why: the cut reads unacknowledged bytes from /proc/net/tcp, which only Linux has. On macOS the watch never
    // guesses: `with no send-queue table a waiting write is still cut, and a buffered one is never guessed at`.
    @EnabledOnOs(OS.LINUX)
    @Test
    fun `a request that fits in the send buffer and is never read is cut at the write timeout`() {
        assertCutAndRetried(upstream(then = Serving.Reads(0)), BUFFERED_BODY)
    }

    // V4-289 (2): every hosted head is https.
    @EnabledOnOs(OS.LINUX)
    @Test
    fun `the same request over TLS is cut at the write timeout`() {
        assertCutAndRetried(upstream(then = Serving.Reads(0), tls = true), BUFFERED_BODY, tls = true)
    }

    // Once the upstream holds every byte written, the watch asks the kernel nothing more until the next write. The
    // pause here is longer than the write timeout and is no stall; the rest fits in the send buffer, and is one.
    @EnabledOnOs(OS.LINUX)
    @Test
    fun `the rest of a request the upstream stops taking after a pause is cut at the write timeout`() {
        val upstream = upstream(then = Serving.Reads(TAKEN_BYTES))
        val http = UpstreamTransport()
            .client(TOTAL_MS, LogSink {}, AtomicBoolean(true), WriteBoundMs { WRITE_TIMEOUT_MS }, UpstreamSockets())

        val cut = runBlocking {
            timedFailure {
                val _ = http.post("http://127.0.0.1:${upstream.port}/v1/messages") { setBody(PausedBody()) }
            }
        }

        assertTrue(cut.ms > HOLD_MS, "the pause alone is no stall: $cut")
        assertTrue(cut.stalled, "the rest is cut and named a stalled write, not left to the turn cap: $cut")
    }

    // V4-289 (2): OkHttp's write timeout closed the SSLSocket from okio's one watchdog thread, and the close
    // waited, with no limit, for the TLS record lock the stalled writer held; every other write timeout in
    // the process waited behind it.
    @Test
    fun `a TLS write the upstream never takes is cut, and holds up no other connection's cut`() {
        val tlsUpstream = upstream(then = Serving.Reads(0), tls = true)
        val plainUpstream = upstream(then = Serving.Reads(0))
        val tls = client(sockets = UpstreamSockets(trust = loopback.trust))
        val plain = client()

        val (tlsCut, plainCut) = runBlocking(Dispatchers.IO) {
            val first =
                async { timedFailure { tls.posted(context(tlsUpstream, tls = true, sends = 1), BIG_BODY) {} } }
            delay(HOLD_MS)
            val second = async { timedFailure { plain.posted(context(plainUpstream, sends = 1), BIG_BODY) {} } }
            awaitAll(first, second)
        }

        assertTrue(plainCut.ms < HANG_BOUND_MS, "the plain connection is cut at its own bound: $plainCut")
        assertTrue(tlsCut.ms < HANG_BOUND_MS, "the TLS connection is cut at its bound: $tlsCut")
        assertTrue(tlsCut.stalled && plainCut.stalled, "both named a stalled write: $tlsCut / $plainCut")
    }

    // V4-289 (3): the retry took another idle connection from the pool, on the same dead path.
    @Test
    fun `the retry after a stall goes out on a new connection, never another pooled one`() {
        val warm = Serving.Answers(WARM_MS, requests = 1)
        val upstream = upstream(warm, warm, then = Serving.Answers(0))
        val client = client()
        runBlocking(Dispatchers.IO) {
            List(2) { async { client.posted(context(upstream), "{}") { "warm" } } }.awaitAll()
        }
        assertEquals(2, upstream.accepted.get(), "two warm connections sit idle in the pool")
        val retries = CopyOnWriteArrayList<String>()

        val answer = runCatching { runBlocking { client.posted(context(upstream, retries), BIG_BODY) { "ok" } } }

        assertEquals(3, upstream.accepted.get(), "the retry went out on a new connection: $answer, $retries")
        assertEquals("ok", answer.getOrNull(), "$answer")
    }

    // V4-289 (4): OkHttp's write timeout is per 64 KiB write, so a link slower than that was cut while it flowed.
    @Test
    fun `a request the upstream keeps taking slowly is never cut`() {
        val upstream = upstream(then = Serving.Answers(0, pauseMs = SLOW_PAUSE_MS))
        val retries = CopyOnWriteArrayList<String>()
        val client = client(
            totalMs = LONG_TOTAL_MS,
            writeTimeoutMs = LOAD_TOLERANT_WRITE_TIMEOUT_MS,
            sockets = UpstreamSockets(sendBufferBytes = SLOW_SEND_BUFFER),
        )

        val answer = runCatching { runBlocking { client.posted(context(upstream, retries), SLOW_BODY) { "ok" } } }

        assertEquals("ok", answer.getOrNull(), "a slow link that flows is never cut: $answer, $retries")
        assertEquals(1, upstream.accepted.get(), "one connection: nothing was cut")
    }

    // V4-289 on macOS: there is no /proc/net/tcp, and the watch never guesses at the kernel. A write waiting
    // in it with nothing accepted is still cut at the bound, over TLS too (the cut takes no TLS lock); a
    // request that fits in the buffers waits for the turn cap, as it did before the row.
    @Test
    fun `with no send-queue table a waiting write is still cut, and a buffered one is never guessed at`() {
        val missing = SendQueues { null }
        val tlsUpstream = upstream(then = Serving.Reads(0), tls = true)
        val plainUpstream = upstream(then = Serving.Reads(0))
        val tls = client(sockets = UpstreamSockets(trust = loopback.trust, queues = missing))
        val plain = client(totalMs = SHORT_TOTAL_MS, sockets = UpstreamSockets(queues = missing))

        val waiting =
            runBlocking { timedFailure { tls.posted(context(tlsUpstream, tls = true, sends = 1), BIG_BODY) {} } }
        val buffered =
            runBlocking { timedFailure { plain.posted(context(plainUpstream, sends = 1), BUFFERED_BODY) {} } }

        assertTrue(waiting.stalled && waiting.ms < HANG_BOUND_MS, "a waiting TLS write is cut: $waiting")
        assertTrue(!buffered.stalled && buffered.ms >= SHORT_TOTAL_MS, "no cut on a guess: $buffered")
    }

    private fun assertCutAndRetried(upstream: Upstream, body: String, tls: Boolean = false) {
        val retries = CopyOnWriteArrayList<String>()
        val started = System.nanoTime()
        val sockets = if (tls) UpstreamSockets(trust = loopback.trust) else UpstreamSockets()

        val thrown = runCatching {
            runBlocking { client(sockets = sockets).posted(context(upstream, retries, tls), body) { "ok" } }
        }.exceptionOrNull()

        val elapsedMs = (System.nanoTime() - started) / 1_000_000
        assertTrue(
            elapsedMs < TOTAL_MS / 2,
            "two attempts, each cut at the ${WRITE_TIMEOUT_MS}ms write timeout, not at the ${TOTAL_MS}ms cap: " +
                "${elapsedMs}ms, $thrown",
        )
        assertTrue(stalled(thrown), "the failure is named a stalled write: $thrown")
        assertEquals(2, upstream.accepted.get(), "the retry went out on a fresh connection")
        val line = retries.single()
        assertTrue(line.startsWith("transport "), "a request the upstream never got whole is no duplicate: $line")
        assertTrue(line.contains("the write stalled"), "the retry line names the stall: $line")
    }

    private fun stalled(thrown: Throwable?): Boolean =
        generateSequence(thrown) { it.cause }.any { it is RequestWriteStalled }

    private suspend fun timedFailure(post: suspend () -> Unit): Cut {
        val started = System.nanoTime()
        val thrown = try {
            post()
            null
        } catch (failure: java.io.IOException) {
            failure
        } catch (failure: RuntimeException) {
            failure
        }
        return Cut((System.nanoTime() - started) / 1_000_000, stalled(thrown), thrown.toString())
    }

    private data class Cut(val ms: Long, val stalled: Boolean, val thrown: String)

    private fun client(
        totalMs: Long = TOTAL_MS,
        writeTimeoutMs: Long = WRITE_TIMEOUT_MS,
        sockets: UpstreamSockets = UpstreamSockets(),
        writeBound: WriteBoundMs = WriteBoundMs { writeTimeoutMs },
    ) =
        UpstreamClient(
            totalTimeoutMs = totalMs,
            client = UpstreamTransport().client(totalMs, LogSink {}, AtomicBoolean(true), writeBound, sockets),
            pacing = RetryPacing(waiter = RecordingWaiter()),
        )

    /** A post that may make [sends] sends: the turn's wait holds RetryEngine's first 1 s wait for a stalled write when
     *  two are allowed, and no wait at all when one is. */
    private fun context(
        upstream: Upstream,
        retries: MutableList<String> = mutableListOf(),
        tls: Boolean = false,
        sends: Int = 2,
    ) = PostContext(
        url = "${if (tls) "https" else "http"}://127.0.0.1:${upstream.port}/v1/messages",
        auth = fakeAuth,
        extraHeaders = { emptyMap() },
        replies = Replies(OpenAiReplies),
        observers = PostObservers(onRetry = RetryNotice { retries += it }),
        limits = PostLimits(
            remainingTurnWait = RemainingTurnWait { if (sends == 1) UNREACHABLE_FIRST_WAIT_MS - 1 else ONE_WAIT_MS },
        ),
    )
}

/** A request that stops for [HOLD_MS] after its first [START_BYTES], then sends the rest at once. */
private class PausedBody : OutgoingContent.WriteChannelContent() {
    override suspend fun writeTo(channel: ByteWriteChannel) {
        channel.writeFully(ByteArray(START_BYTES))
        channel.flush()
        delay(HOLD_MS)
        channel.writeFully(BUFFERED_BODY.toByteArray())
    }
}

/** What the upstream does on one connection. */
private sealed class Serving {
    /** Reads [bytes] of the request and then stops reading, with the connection left open. */
    data class Reads(val bytes: Int) : Serving()

    /** Reads each request ([SLOW_CHUNK] bytes every [pauseMs] when that is set), takes [prefillMs] as a
     *  model's prefill would, and answers 200; after [requests] of them it stops reading, left open. */
    data class Answers(val prefillMs: Long, val requests: Int = Int.MAX_VALUE, val pauseMs: Long = 0) : Serving()
}

/**
 * An upstream on loopback with a small receive window, plain or TLS. Its Nth connection does [first]'s
 * Nth [Serving], and every later one does [then].
 */
private class Upstream(private val first: List<Serving>, private val then: Serving, tls: SSLContext?) : AutoCloseable {
    private val server: ServerSocket = (tls?.serverSocketFactory?.createServerSocket() ?: ServerSocket()).apply {
        receiveBufferSize = SMALL_WINDOW
        bind(InetSocketAddress(InetAddress.getLoopbackAddress(), 0))
    }
    private val sockets = CopyOnWriteArrayList<Socket>()
    val accepted = AtomicInteger()
    val port: Int get() = server.localPort

    /** V4-307: each connection this upstream could not serve, and why; [close] fails the test on any. */
    private val faults = CopyOnWriteArrayList<String>()

    // V4-307: every thread this upstream serves on is started with it, never one per connection. A thread
    // started per connection at a full build scope (one capped at 512 tasks) throws OutOfMemoryError, which
    // left this accept loop: the retry's connection was never accepted, and the arms read that as the
    // client never dialing one.
    private val pool = ThreadPoolExecutor(
        SERVE_THREADS,
        SERVE_THREADS,
        0L,
        TimeUnit.MILLISECONDS,
        SynchronousQueue(),
        { task -> Thread(task, "v4272-upstream-conn").apply { isDaemon = true } },
    ).apply { val _ = prestartAllCoreThreads() }

    init {
        val _ = thread(isDaemon = true, name = "v4272-upstream") {
            while (true) {
                val socket = runCatching { server.accept() }.getOrElse { failure ->
                    HandledFailures.record("test.write_stall.accept", failure)
                    null
                } ?: break
                val connection = accepted.getAndIncrement()
                val serving = first.getOrElse(connection) { then }
                sockets += socket
                val dispatched = runCatching {
                    pool.execute {
                        HandledFailures.recordResult(
                            runCatching { serve(socket, serving) },
                            "test.write_stall.serve_connection",
                        )
                    }
                }
                dispatched.exceptionOrNull()?.let { why ->
                    faults += "connection $connection refused: $why"
                    HandledFailures.recordResult(runCatching { socket.close() }, "test.write_stall.close_rejected")
                }
            }
        }
    }

    private fun serve(socket: Socket, serving: Serving) {
        (socket as? SSLSocket)?.startHandshake()
        val input = BufferedInputStream(socket.getInputStream())
        when (serving) {
            is Serving.Reads -> input.readNBytes(serving.bytes)
            is Serving.Answers -> repeat(serving.requests) {
                if (!readRequest(input, serving.pauseMs)) return
                runBlocking { delay(serving.prefillMs) }
                socket.getOutputStream().apply {
                    write("HTTP/1.1 200 OK\r\nContent-Type: text/plain\r\nContent-Length: 2\r\n\r\nok".toByteArray())
                    flush()
                }
            }
        }
    }

    /** One request, head and body; false when the connection closed first. */
    private fun readRequest(input: InputStream, pauseMs: Long): Boolean {
        val head = StringBuilder()
        while (!head.endsWith("\r\n\r\n")) {
            val b = input.read()
            if (b < 0) return false
            head.append(b.toChar())
        }
        var left = head.lines().firstOrNull { it.startsWith("content-length:", ignoreCase = true) }
            ?.substringAfter(':')?.trim()?.toInt() ?: 0
        while (left > 0) {
            val read = input.readNBytes(if (pauseMs > 0) minOf(SLOW_CHUNK, left) else left).size
            if (read == 0) return false
            left -= read
            if (pauseMs > 0) runBlocking { delay(pauseMs) }
        }
        return true
    }

    override fun close() {
        server.close()
        sockets.forEach { socket ->
            HandledFailures.recordResult(runCatching { socket.close() }, "test.write_stall.close_socket")
        }
        val _ = pool.shutdownNow()
        check(faults.isEmpty()) { "the upstream could not serve every connection: $faults" }
    }
}

private const val LOOPBACK_TLS_PASS = "v4-289-loopback-only"

/** A self-signed certificate for 127.0.0.1, made on first use by the JDK's own keytool inside [dir] (the test's
 *  own @TempDir, deleted with it), never checked in. */
private class LoopbackTls(private val dir: Path) {

    private val keys: KeyStore by lazy {
        val file = dir.resolve("upstream.p12")
        val keytool = Path.of(System.getProperty("java.home"), "bin", "keytool").toString()
        val process = ProcessBuilder(
            keytool, "-genkeypair", "-alias", "upstream", "-keyalg", "EC", "-groupname", "secp256r1",
            "-dname", "CN=127.0.0.1", "-ext", "SAN=ip:127.0.0.1", "-validity", "2", "-storetype", "PKCS12",
            "-keystore", file.toString(), "-storepass", LOOPBACK_TLS_PASS, "-keypass", LOOPBACK_TLS_PASS,
        ).redirectErrorStream(true).start()
        val output = process.inputStream.readAllBytes().decodeToString()
        check(process.waitFor() == 0) { "keytool failed: $output" }
        val pass = LOOPBACK_TLS_PASS.toCharArray()
        KeyStore.getInstance("PKCS12").apply { Files.newInputStream(file).use { load(it, pass) } }
    }

    val server: SSLContext by lazy {
        val managers = KeyManagerFactory.getInstance(KeyManagerFactory.getDefaultAlgorithm())
            .apply { init(keys, LOOPBACK_TLS_PASS.toCharArray()) }.keyManagers
        SSLContext.getInstance("TLS").apply { init(managers, null, null) }
    }

    val trust: X509TrustManager by lazy {
        val anchors = KeyStore.getInstance(KeyStore.getDefaultType()).apply {
            load(null, null)
            setCertificateEntry("upstream", keys.getCertificate("upstream"))
        }
        TrustManagerFactory.getInstance(TrustManagerFactory.getDefaultAlgorithm()).apply { init(anchors) }
            .trustManagers.filterIsInstance<X509TrustManager>().single()
    }
}
