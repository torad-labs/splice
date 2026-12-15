// The daemon keeps each local runtime's reach from a background probe, off the request path: a read of the
// last answer never waits on a probe, a silent runtime is named, and a runtime that returns is dropped.
package splice.app.probe

import kotlinx.coroutines.CompletableDeferred
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertTimeoutPreemptively
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.function.ThrowingSupplier
import splice.app.cli.status.LocalRuntimeReach
import splice.app.provider.local.LocalProbeInputs
import splice.core.topology.AuthConfig
import splice.core.topology.ClaudeWrapperConfig
import splice.core.topology.Dialect
import splice.core.topology.HeadConfig
import splice.core.topology.ProviderConfig
import splice.core.topology.Topology
import splice.core.util.LogSink
import splice.upstream.transport.LocalHttp
import splice.upstream.transport.LocalHttpReply
import java.time.Duration
import java.util.Collections
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.concurrent.thread

class LocalRuntimeWatchTest {
    private val logged = mutableListOf<String>()

    private fun local(port: Int) = ProviderConfig(
        dialect = Dialect.OPENAI_CHAT,
        baseUrl = "http://127.0.0.1:$port/v1",
        auth = AuthConfig(kind = "api-key", env = "TEST_LOCAL_KEY"),
    )

    private fun head(provider: String, port: Int) = HeadConfig(
        provider = provider,
        port = port,
        discoveryPrefix = "$provider--",
        pinnedModel = "m",
        claude = ClaudeWrapperConfig(command = "claude-$provider"),
    )

    private val topology = Topology(
        providers = mapOf("bonsai-rt" to local(8099), "glml-rt" to local(8101)),
        heads = linkedMapOf("bonsai" to head("bonsai-rt", 3108), "glml53" to head("glml-rt", 3111)),
    )

    private fun watch(http: LocalHttp) = LocalRuntimeWatch(
        topology = topology,
        log = LogSink { logged += it },
        reach = LocalRuntimeReach(http, waitMs = PROBE_WAIT_MS),
    )

    @Test
    fun `nothing is claimed before the first probe has answered`() {
        assertEquals(emptyMap<String, String>(), watch { _, _, _ -> null }.notAnswering())
    }

    @Test
    fun `a probe's answer is held, naming the silent runtime and not the one that answers`() {
        val watch = watch { _, url, _ -> LocalHttpReply(200, "{}").takeIf { url.contains(":8101") } }
        watch.tick()
        assertEquals(mapOf("bonsai" to ":8099"), watch.notAnswering())
    }

    @Test
    fun `a runtime coming back is dropped at the next probe, and both changes are logged once`() {
        val up = AtomicBoolean(false)
        val watch = watch { _, _, _ -> LocalHttpReply(200, "{}").takeIf { up.get() } }
        watch.tick()
        watch.tick()
        assertEquals(setOf("bonsai", "glml53"), watch.notAnswering().keys)
        up.set(true)
        watch.tick()
        assertEquals(emptyMap<String, String>(), watch.notAnswering())
        assertEquals(1, logged.count { it.contains("runtime not answering on :8099") }, logged.toString())
        assertEquals(1, logged.count { it.contains("bonsai") && it.contains("answering again") }, logged.toString())
    }

    @Test
    fun `a read never waits on a probe that is still running`() {
        val wedged = CountDownLatch(1)
        val watch = watch { _, _, _ ->
            wedged.await(WEDGE_S, TimeUnit.SECONDS)
            null
        }
        val probing = thread { watch.tick() }
        try {
            val bound = Duration.ofMillis(READ_BOUND_MS)
            val read = assertTimeoutPreemptively(bound, ThrowingSupplier { watch.notAnswering() })
            assertEquals(emptyMap<String, String>(), read, "the probe has not landed, so nothing is claimed yet")
        } finally {
            wedged.countDown()
            probing.join()
        }
    }

    @Test
    fun `a watch that dies stops claiming what it can no longer measure, and says so`() {
        val watch = watch { _, _, _ -> null }
        watch.tick()
        assertEquals(setOf("bonsai", "glml53"), watch.notAnswering().keys)
        watch.supervise(CompletableDeferred<Unit>().also { it.completeExceptionally(IllegalStateException("boom")) })
        assertEquals(emptyMap<String, String>(), watch.notAnswering())
        assertTrue(logged.any { it.contains("DIED") }, logged.toString())
    }

    private fun remoteWatch(
        reachUrls: MutableList<String>,
        refreshUrls: MutableList<String>,
        refreshed: MutableList<String>,
    ): LocalRuntimeWatch {
        val remoteProvider = ProviderConfig(
            dialect = Dialect.OPENAI_CHAT,
            baseUrl = "https://gateway.example.invalid/v1",
            auth = AuthConfig(kind = "api-key", env = "TEST_REMOTE_LOCAL_KEY"),
            local = true,
        )
        val mixed = Topology(
            providers = mapOf("bonsai-rt" to local(8099), "remote-rt" to remoteProvider),
            heads = linkedMapOf("bonsai" to head("bonsai-rt", 3108), "remote" to head("remote-rt", 3112)),
        )
        val probeInputs = LocalProbeInputs(
            LocalHttp { method, url, _ ->
                refreshUrls += "$method $url"
                when {
                    url.endsWith("/v1/models") -> LocalHttpReply(200, """{"data":[{"id":"m"}]}""")
                    url.endsWith("/props") -> LocalHttpReply(200, """{"default_generation_settings":{"n_ctx":65536}}""")
                    else -> LocalHttpReply(404, "{}")
                }
            },
        )
        return LocalRuntimeWatch(
            topology = mixed,
            log = LogSink { logged += it },
            // The gateway keeps remote-rt's rows under its own key (no head is named remote-rt), so the runtime is
            // refreshed for it too. Only the head's asks go to the runtime here, so their order reads plainly.
            windows = LocalWindowRefresh { key, selection, provider ->
                refreshed += key
                if (key in mixed.heads) probeInputs.check(provider, "secret", provider.catalogFor(selection))
            },
            reach = LocalRuntimeReach(
                http = LocalHttp { _, url, _ ->
                    reachUrls += url
                    LocalHttpReply(200, "{}")
                },
                waitMs = PROBE_WAIT_MS,
            ),
        )
    }

    @Test
    fun `a remote local=true provider polls at 60 s cadence and refreshes llama-server through props alone`() {
        val reachUrls = Collections.synchronizedList(mutableListOf<String>())
        val refreshUrls = Collections.synchronizedList(mutableListOf<String>())
        val refreshed = Collections.synchronizedList(mutableListOf<String>())
        val watch = remoteWatch(reachUrls, refreshUrls, refreshed)

        watch.tick()
        // One probe of the runtime answers for the head and the gateway's provider of it; each is refreshed.
        assertEquals(1, reachUrls.count { it.contains("gateway.example.invalid") })
        assertEquals(setOf("remote", "remote-rt"), refreshed.filter { it.startsWith("remote") }.toSet())
        assertEquals(
            listOf(
                "GET https://gateway.example.invalid/api/version",
                "GET https://gateway.example.invalid/api/v0/models",
                "GET https://gateway.example.invalid/v1/models",
                "GET https://gateway.example.invalid/props",
            ),
            refreshUrls.filter { it.contains("gateway.example.invalid") },
        )

        refreshUrls.clear()
        refreshed.clear()
        repeat(REMOTE_SKIP_TICKS) { watch.tick() }
        assertEquals(1, reachUrls.count { it.contains("gateway.example.invalid") })
        assertEquals(emptyList<String>(), refreshUrls.filter { it.contains("gateway.example.invalid") })
        assertEquals(emptyList<String>(), refreshed.filter { it.startsWith("remote") })

        watch.tick()
        assertEquals(2, reachUrls.count { it.contains("gateway.example.invalid") })
        assertEquals(setOf("remote", "remote-rt"), refreshed.filter { it.startsWith("remote") }.toSet())
        assertEquals(
            listOf("GET https://gateway.example.invalid/props"),
            refreshUrls.filter { it.contains("gateway.example.invalid") },
        )
    }
}

// why: a bound on the probe and on the read is only a ceiling, so a loaded machine never reads a runtime that
// answered as silent; the wedge outlasts both, and the test releases it.
private const val PROBE_WAIT_MS = 30_000L
private const val READ_BOUND_MS = 10_000L
private const val WEDGE_S = 60L
private const val REMOTE_SKIP_TICKS = 11
