// NEW: server mode (docs/specs/server-mode.md, F4 and the readiness probe). How each server of a pool is asked whether
// it can take a turn. `[server.probe] kind = "health"`, the default, asks `/health` as server mode always did: the same
// request, the same interval (`health_seconds`), and every server up from the start. `kind = "completion"` asks the
// server to really complete a minimal request for the probe's model, in its provider's dialect (ReadinessProbe) and
// with the login a turn of it sends, every `every_seconds` and within `timeout_seconds`; with `at_start` (the default)
// a server takes no turn until its first completion comes back. Either kind trusts what a turn of the provider trusts,
// its `ca_file` included, and is bounded over its whole answer, body and all.
package splice.server.pool

import kotlinx.coroutines.runInterruptible
import kotlinx.coroutines.withTimeoutOrNull
import splice.core.auth.AuthProvider
import splice.core.auth.CredentialKey
import splice.core.topology.ProviderConfig
import splice.core.topology.ServerProbe
import splice.core.topology.UpstreamConfig
import splice.core.util.LogSink
import splice.upstream.ReadinessProbe
import splice.upstream.ReadinessReading
import splice.upstream.tls.ProviderTrust
import splice.upstream.transport.HealthHttp
import splice.upstream.transport.LocalHttp
import splice.upstream.transport.LocalHttpReply
import splice.upstream.transport.UpstreamHeaders
import java.nio.file.Path
import java.time.Duration
import java.util.concurrent.TimeUnit
import javax.net.ssl.X509TrustManager

/** What a pooled server is asked by a completion probe, as the head's arm knows it: its dialect's question
 *  ([readiness]), and what a turn of it carries, the login [auth] holds and the provider's [configured] headers. */
public class PoolReadiness(
    internal val readiness: ReadinessProbe,
    private val auth: AuthProvider,
    private val configured: Map<String, String>,
) {
    /** The headers a probe carries now, as a turn's are composed: the credential in the header it rides in, then
     *  [configured] except that header, which the credential always wins, then the identity answer encoding. Read as
     *  a turn reads its login, which may renew it first. A provider with no credential now sends [configured] alone,
     *  and its server's refusal is what the probe reads. */
    internal suspend fun headers(): Map<String, String> {
        val creds = auth.credentials() ?: return configured
        val carriers = CredentialKey.headers(creds, emptyMap()).keys
        val beside = configured.filterKeys { name -> carriers.none { it.equals(name, ignoreCase = true) } }
        return UpstreamHeaders.compose(creds, beside)
    }
}

/** How every server of one pool is asked whether it can take a turn, and how often. */
internal sealed class PoolCheck {
    /** How long one check waits for the next, in milliseconds. */
    abstract val everyMs: Long

    /** Whether a server takes turns before its first check comes back. */
    abstract val startHealthy: Boolean

    /** Asks [upstream] once. */
    abstract suspend fun ask(upstream: UpstreamConfig): ReadinessReading

    /** [client]'s answer to [method] [url] if the whole of it, headers and body, came back within [timeout]; null if
     *  none did. Java 21's request timeout ends at the headers. Interrupting the send cancels the exchange while its
     *  body handler is still reading, so even an unfinished response cannot freeze this member's reading or keep it
     *  advertised as ready. */
    protected suspend fun within(
        timeout: Duration,
        client: LocalHttp,
        method: String,
        url: String,
        body: String?,
    ): LocalHttpReply? = withTimeoutOrNull(timeout.toMillis()) { runInterruptible { client(method, url, body) } }

    /** `kind = "health"`: `GET /health` beside the server's API root with the headers a turn carries, up on any 2xx
     *  that comes back whole within [timeout]. */
    class Health(
        override val everyMs: Long,
        private val headers: ServerHeaders,
        private val timeout: Duration,
        private val http: HealthHttp,
    ) : PoolCheck() {
        override val startHealthy: Boolean = true

        override suspend fun ask(upstream: UpstreamConfig): ReadinessReading {
            val reply = within(timeout, http.with(headers.now()), "GET", upstream.healthUrl, null)
                ?: return ReadinessReading(false, "no answer within ${timeout.seconds} s")
            return ReadinessReading(reply.status in OK_FROM until OK_BELOW, "HTTP ${reply.status}")
        }
    }

    /** `kind = "completion"`: the server is asked to complete [model]'s minimal request in its dialect, and is up only
     *  on a completion's envelope that comes back within [timeout]. */
    class Completion(
        private val ready: PoolReadiness,
        private val model: String,
        private val timeout: Duration,
        override val everyMs: Long,
        override val startHealthy: Boolean,
        private val http: HealthHttp,
    ) : PoolCheck() {
        override suspend fun ask(upstream: UpstreamConfig): ReadinessReading {
            val request = ready.readiness.request(upstream.base, model)
            val reply = within(timeout, http.with(ready.headers()), "POST", request.url, request.body)
                ?: return ReadinessReading(false, "no answer within ${timeout.seconds} s")
            return ready.readiness.read(reply.status, reply.body)
        }
    }

    /** The configured check policy and the directory provider-relative files resolve against. Every check of a pool
     *  goes through one client of [http]'s, trusting what a turn of its provider trusts: Java's roots, the system's and
     *  the provider's own `ca_file`. */
    class Plan(
        private val http: CheckHttp,
        private val log: LogSink,
        private val probe: ServerProbe = ServerProbe(),
        private val configDir: Path? = null,
    ) {
        fun trust(key: String, provider: ProviderConfig): X509TrustManager =
            ProviderTrust(log).manager(key, provider.caFile, configDir)

        fun of(
            provider: ProviderConfig,
            headers: ServerHeaders,
            ready: PoolReadiness,
            trust: X509TrustManager,
        ): PoolCheck {
            if (probe.kind != COMPLETION_KIND) {
                val timeout = Duration.ofSeconds(HEALTH_TIMEOUT_S)
                val interval = TimeUnit.SECONDS.toMillis(provider.healthSeconds.toLong())
                return Health(interval, headers, timeout, http.of(trust, timeout))
            }
            val timeout = Duration.ofSeconds(probe.timeoutSeconds.toLong())
            return Completion(
                ready,
                checkNotNull(probe.model) { "a completion probe names its model (boot refuses one that does not)" },
                timeout,
                TimeUnit.SECONDS.toMillis(probe.everySeconds.toLong()),
                startHealthy = !probe.atStart,
                http = http.of(trust, timeout),
            )
        }
    }
}

// How long a `/health` check waits for the whole of its answer, headers and body: what bounded its headers before.
private const val HEALTH_TIMEOUT_S = 5L

// The statuses that say a server can take a turn, the 2xx: llama-server answers 200 once its model is loaded and 503
// before.
private const val OK_FROM = 200

// The first status past the 2xx: an answer under it, from 200 up, is a healthy server's.
private const val OK_BELOW = 300

// The probe kind that asks for a completion; any other is the health probe (boot refuses a kind that is neither).
private const val COMPLETION_KIND = "completion"
