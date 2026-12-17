// Whether each local runtime on this machine would serve a turn now, asked when availability is read (RuntimeHealth).
package splice.app.control.api

import splice.accounts.availability.RuntimeHealth
import splice.accounts.availability.RuntimeReading
import splice.app.cli.status.LocalRuntimeReach
import splice.app.provider.local.JdkHealthHttp
import splice.upstream.transport.LocalHttp
import splice.upstream.transport.LocalHttpReply
import java.net.URI
import java.time.Duration
import java.util.concurrent.CompletableFuture
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit

/**
 * Asks each runtime's `GET /health` at once and gives each at most [waitMs], so `splice accounts` stays inside its own
 * read timeout. Only runtimes on this machine are asked: a remote `local = true` server is reached across a network and
 * may guard every route, so its silence here would prove nothing. A read wakes nothing (Rig's gateway answers it from
 * its own state, never by renting a box), and no credential is sent: any answer at all says the runtime is up.
 */
internal class LocalRuntimeHealth(
    private val waitMs: Long = HEALTH_WAIT_MS,
    private val http: LocalHttp = JdkHealthHttp(timeout = Duration.ofMillis(HEALTH_WAIT_MS)).with(emptyMap()),
    private val reach: LocalRuntimeReach = LocalRuntimeReach(),
) {
    private val health = RuntimeHealth()

    /** Provider key to what its runtime says, for each of [runtimeUrls] (key to base URL) on this machine. */
    fun read(runtimeUrls: Map<String, String>): Map<String, RuntimeReading?> {
        val here = runtimeUrls.filterValues(reach::isLoopback)
        if (here.isEmpty()) return emptyMap()
        val roots = here.mapValues { (_, url) -> url.trimEnd('/').removeSuffix("/v1") }
        val replies = Executors.newVirtualThreadPerTaskExecutor().use { executor ->
            val asked = roots.values.distinct().associateWith { root ->
                CompletableFuture.supplyAsync({ http("GET", "$root/health", null) }, executor)
                    .completeOnTimeout(null, waitMs, TimeUnit.MILLISECONDS)
            }
            val answered = asked.mapValues { it.value.join() }
            executor.shutdownNow()
            answered
        }
        return roots.mapValues { (_, root) ->
            val reply: LocalHttpReply? = replies[root]
            health.read(endpoint(root), reply?.status, reply?.body.orEmpty())
        }
    }

    private fun endpoint(root: String): String {
        val url = URI(root)
        return if (url.port > 0) "${url.host}:${url.port}" else url.host
    }
}

// why: `splice accounts` reads availability with a 1.5 s timeout; a silent runtime must not use all of it.
private const val HEALTH_WAIT_MS = 700L
