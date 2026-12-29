// Shared factory for bounded non-streaming HTTP clients (JDK and Ktor Java engine).
//
// Upstream streaming turns keep their own OkHttp transport (UpstreamTransport) because JDK HttpClient exposes no
// TCP keepalive socket options; this factory covers small request/response clients (alerts, probes, doctor, CLI)
// so features do not construct ad-hoc pools with inconsistent timeout or redirect settings.
package splice.http

import io.ktor.client.engine.java.Java
import io.ktor.client.plugins.HttpTimeout
import java.net.ProxySelector
import java.net.http.HttpClient
import java.time.Duration
import java.util.concurrent.Executor
import javax.net.ssl.SSLContext

// why: ten seconds bounds one outbound request/response round trip for small non-streaming clients (webhooks, probes)
// so a stalled endpoint never holds caller coroutines open indefinitely.
private const val DEFAULT_CLIENT_TIMEOUT_MS = 10_000L

/** Constructs bounded JDK and Ktor Java HTTP clients with explicit redirect and timeout defaults. */
public class HttpClients {
    /** Builds a JDK [HttpClient] with the given [redirects] policy and optional [connectTimeout]. */
    public fun jdk(
        connectTimeout: Duration? = null,
        redirects: HttpClient.Redirect = HttpClient.Redirect.NEVER,
        proxy: ProxySelector? = null,
        sslContext: SSLContext? = null,
    ): HttpClient = jdk(null, connectTimeout, redirects, proxy, sslContext)

    /** A null version retains the JDK's negotiated protocol. */
    public fun jdk(
        version: HttpClient.Version?,
        connectTimeout: Duration? = null,
        redirects: HttpClient.Redirect = HttpClient.Redirect.NEVER,
        proxy: ProxySelector? = null,
        sslContext: SSLContext? = null,
    ): HttpClient {
        val builder = HttpClient.newBuilder().followRedirects(redirects)
        if (version != null) builder.version(version)
        if (connectTimeout != null) builder.connectTimeout(connectTimeout)
        if (proxy != null) builder.proxy(proxy)
        if (sslContext != null) builder.sslContext(sslContext)
        return builder.build()
    }

    /** For a caller that decides which thread runs the client's work and callbacks. */
    public fun jdk(connectTimeout: Duration, executor: Executor): HttpClient =
        HttpClient.newBuilder().followRedirects(HttpClient.Redirect.NEVER).connectTimeout(connectTimeout)
            .executor(executor).build()

    /** Builds a Ktor Java-engine client bounded by connect, request, and socket timeouts. */
    public fun ktorJava(
        timeoutMs: Long = DEFAULT_CLIENT_TIMEOUT_MS,
        connectTimeoutMs: Long = timeoutMs,
        socketTimeoutMs: Long = timeoutMs,
        followRedirects: Boolean = true,
    ): io.ktor.client.HttpClient = javaEngine(followRedirects, timeoutMs, connectTimeoutMs, socketTimeoutMs)

    /** Login exchanges keep their original protocol pin and independent connection and response deadlines. */
    public fun ktorJava(
        version: HttpClient.Version,
        timeoutMs: Long,
        connectTimeoutMs: Long,
        socketTimeoutMs: Long,
    ): io.ktor.client.HttpClient = javaEngine(true, timeoutMs, connectTimeoutMs, socketTimeoutMs, version)

    /** For transports whose coroutine owns the entire deadline, including body processing. */
    public fun javaEngine(followRedirects: Boolean): io.ktor.client.HttpClient =
        javaEngine(followRedirects, null, null, null)

    private fun javaEngine(
        followRedirects: Boolean,
        request: Long?,
        connect: Long?,
        socket: Long?,
        version: HttpClient.Version? = null,
    ): io.ktor.client.HttpClient = io.ktor.client.HttpClient(Java) {
        this.followRedirects = followRedirects
        if (version != null) engine { protocolVersion = version }
        if (request != null) {
            install(HttpTimeout) {
                connectTimeoutMillis = connect
                requestTimeoutMillis = request
                socketTimeoutMillis = socket
            }
        }
    }
}
