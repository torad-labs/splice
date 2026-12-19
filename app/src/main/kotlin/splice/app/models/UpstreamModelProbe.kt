package splice.app.models

import kotlinx.coroutines.runInterruptible
import kotlinx.coroutines.withTimeoutOrNull
import splice.app.server.CheckHttp
import splice.app.server.PoolReadiness
import splice.core.topology.ProviderConfig
import splice.core.topology.UpstreamConfig
import splice.core.topology.catalog.ModelListHeaders
import splice.core.util.Cancellables
import splice.core.util.HandledFailures
import splice.core.wire.HttpStatus
import splice.models.list.ListedModel
import splice.models.list.ModelList
import java.time.Duration
import javax.net.ssl.X509TrustManager

// why: use the health probe's short whole-answer budget so a stalled roster body cannot indefinitely hold a model lane.
private const val MODEL_TIMEOUT_SECONDS = 5L

/** One pool's model-list client uses the same trust as its health probe but never runs in its health loop. */
internal class UpstreamModelProbe(
    private val provider: ProviderConfig,
    private val readiness: PoolReadiness,
    trust: X509TrustManager,
    http: CheckHttp,
    private val singleUrl: Boolean,
) {
    private val timeout = Duration.ofSeconds(MODEL_TIMEOUT_SECONDS)
    private val http = http.of(trust, timeout)

    fun url(member: UpstreamConfig): String = provider.copy(
        baseUrl = member.base,
        modelsUrl = provider.modelsUrl.takeIf { singleUrl },
    ).rosterUrl

    /** Null is a failed sample, distinct from a successful empty list. No credential or response diagnostics leave. */
    suspend fun sample(url: String): List<ListedModel>? = withTimeoutOrNull(timeout.toMillis()) {
        Cancellables.runCatchingBestEffort {
            val client = http.with(ModelListHeaders.filling(provider.dialect, readiness.headers()))
            // Asked and read as discovery asks and reads a list: an Anthropic one for its largest page, each dated ID
            // answering to its undated one too (Dialect.listPage, Dialect.undated). [url] stays the bare one.
            val reply = runInterruptible { client("GET", provider.dialect.listPage(url), null) }
            if (reply?.status == HttpStatus.OK) ModelList.rows(reply.body, provider.dialect) else null
        }.onFailure { HandledFailures.record("models.upstream_probe.sample", it) }.getOrNull()
    }
}
