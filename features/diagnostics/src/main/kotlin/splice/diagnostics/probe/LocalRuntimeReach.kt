// NEW: V4-415. Whether each local runtime answers right now, asked by `splice status` of every local provider. The
// gateway serves a local provider even when its runtime is down (turns fail until it is up), so the config and the key
// say nothing about whether a turn would work; the runtime's own answer does.
package splice.diagnostics.probe

import splice.core.topology.ProviderConfig
import splice.core.util.Cancellables
import splice.core.util.EnvReader
import splice.core.util.HandledFailures
import splice.upstream.transport.HealthHttp
import splice.upstream.transport.JdkHealthHttp
import splice.upstream.transport.LocalHttp
import java.net.MalformedURLException
import java.net.URI
import java.net.URISyntaxException
import java.util.concurrent.CompletableFuture
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit

/** Probes every distinct local runtime at once and gives each at most [waitMs]: status is a
 *  command an operator waits on, so a wedged runtime reads as not answering instead of holding it. */
public class LocalRuntimeReach(
    private val http: LocalHttp? = null,
    private val waitMs: Long = ANSWER_WAIT_MS,
    private val probeInputs: LocalProbeInputs = LocalProbeInputs(),
    private val healthHttp: HealthHttp = JdkHealthHttp(),
) {
    /** Whether [baseUrl] names a loopback address on this machine; remote `local = true` providers sit outside it.
     *  Malformed URLs are treated as non-loopback rather than crashing the watch loop. */
    public fun isLoopback(baseUrl: String): Boolean = try {
        URI(baseUrl).host?.lowercase() in LOOPBACK
    } catch (failure: URISyntaxException) {
        HandledFailures.record("cli.local_runtime_reach.parse_base_url", failure)
        false
    }

    /** Each key of [runtimes] to the endpoint (`:8099` on this machine, `host:port` elsewhere) of its runtime when
     *  that does not answer; one that is not a local runtime is never probed. `splice status` asks it of the
     *  providers splice.toml declares, by provider key (Nov 30, 2026); the daemon's watch of what it runs. When
     *  [includeRemote] is false, remote `local = true` runtimes outside loopback are skipped on this tick (#703). */
    public fun notAnswering(
        runtimes: Map<String, ProviderConfig>,
        env: EnvReader = EnvReader(System::getenv),
        includeRemote: Boolean = true,
    ): Map<String, String> {
        val targets = runtimes.mapNotNull { (key, config) ->
            val provider = config.takeIf { it.isLocal } ?: return@mapNotNull null
            if (!includeRemote && !isLoopback(provider.baseUrl)) return@mapNotNull null
            val headers = probeInputs.headers(provider, probeInputs.bearer(key, provider, env))
                .entries.associate { (name, value) -> name.lowercase() to value }
            key to ProbeTarget(provider.baseUrl.trimEnd('/'), headers)
        }
        if (targets.isEmpty()) return emptyMap()
        val executor = Executors.newVirtualThreadPerTaskExecutor()
        val replies = targets.map { it.second }.distinct().associateWith { target ->
            CompletableFuture.supplyAsync({ answers(target) }, executor)
                .completeOnTimeout(false, waitMs, TimeUnit.MILLISECONDS)
        }
        val silent = replies.mapValues { it.value.join() }.filterValues { !it }.keys
        // Cut and left behind, never waited for: a client deaf to the interrupt ends on its own timeout.
        val _ = executor.shutdownNow()
        return targets.filter { it.second in silent }.associate { (key, target) -> key to endpoint(target.baseUrl) }
    }

    /** One request carrying the provider's headers and bearer (#703), so a keyed runtime answers 200 rather than
     *  logging 401s forever. Any HTTP reply counts as up; only silence is down. */
    private fun answers(target: ProbeTarget): Boolean {
        val client = http ?: healthHttp.with(target.headers)
        return client("GET", target.baseUrl.trimEnd('/') + "/models", null) != null
    }

    private fun endpoint(baseUrl: String): String = Cancellables.runCatchingBestEffort {
        val url = URI(baseUrl).toURL()
        val port = url.port.takeIf { it > 0 } ?: url.defaultPort
        if (url.host.lowercase() in LOOPBACK) ":$port" else "${url.host}:$port"
    }.onFailure { failure ->
        when (failure) {
            is URISyntaxException, is MalformedURLException, is IllegalArgumentException ->
                HandledFailures.record("cli.local_runtime_reach.endpoint", failure)
            else -> throw failure
        }
    }.getOrDefault(baseUrl)
}

private data class ProbeTarget(val baseUrl: String, val headers: Map<String, String>) {
    override fun toString(): String = "ProbeTarget($baseUrl)"
}

// Long enough for a runtime that is up but slow to reach the first byte, short enough that status
// stays a command you wait on; a refused connection answers at once, so only a wedge spends it.
private const val ANSWER_WAIT_MS = 3_000L
private val LOOPBACK = setOf("localhost", "127.0.0.1", "::1", "[::1]", "0.0.0.0")
