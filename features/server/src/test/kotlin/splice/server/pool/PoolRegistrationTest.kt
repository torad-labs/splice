// Pools made while other things happen to the registry (docs/specs/server-mode.md, F4): heads built side by side, and a
// live start that names a new `inflight_per_upstream` while one is being built. Each pool's server is a real one on
// loopback, and a check reads its headers as the pool is made, which is where these tests step in.
package splice.server.pool

import com.sun.net.httpserver.HttpServer
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNotNull
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Test
import splice.core.auth.AuthDescription
import splice.core.auth.AuthProvider
import splice.core.auth.Credentials
import splice.core.pool.UpstreamPool
import splice.core.topology.AuthConfig
import splice.core.topology.Dialect
import splice.core.topology.ProviderConfig
import splice.core.topology.UpstreamConfig
import splice.core.util.LogSink
import splice.dialect.chat.ChatReadinessProbe
import splice.upstream.Ticker
import java.net.InetSocketAddress
import java.util.concurrent.CompletableFuture
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.CyclicBarrier
import java.util.concurrent.TimeUnit
import java.util.concurrent.locks.LockSupport
import kotlin.concurrent.thread

internal class PoolRegistrationTest {
    private val server = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0).apply {
        createContext("/") { exchange -> exchange.use { it.sendResponseHeaders(200, -1) } }
        start()
    }
    private val scope = CoroutineScope(SupervisorJob())

    private val box = ProviderConfig(
        dialect = Dialect.OPENAI_CHAT,
        auth = AuthConfig(kind = "api-key", env = "BOX_KEY"),
        upstreams = listOf(UpstreamConfig("gpu-1", "http://127.0.0.1:${server.address.port}/v1")),
        healthSeconds = 2,
    )

    private val ready = PoolReadiness(
        ChatReadinessProbe("max_tokens"),
        object : AuthProvider {
            override suspend fun credentials(): Credentials? = null

            override suspend fun describe(): AuthDescription = AuthDescription(false, "api-key")
        },
        emptyMap(),
    )

    @AfterEach
    fun stop() {
        scope.cancel()
        server.stop(0)
    }

    /** Pools whose first health check runs on the thread that makes them, and is not repeated. */
    private fun pools(): UpstreamPools = UpstreamPools(
        scope = scope,
        log = LogSink { },
        dispatcher = Dispatchers.Unconfined,
        ticker = Ticker { false },
    )

    @Test
    fun `pools made at the same moment are listed in the order they were made`() {
        repeat(ROUNDS) { round ->
            val pools = pools()
            val made = CopyOnWriteArrayList<String>()
            val together = CyclicBarrier(HEADS)
            val builders = (1..HEADS).map { head ->
                thread {
                    together.await(WITHIN_S, TimeUnit.SECONDS)
                    val key = "box-$head"
                    pools.of(key, box, ready) {
                        made.addIfAbsent(key)
                        emptyMap()
                    }
                }
            }
            builders.forEach { it.join() }
            assertEquals(made.toList(), pools.all().map(UpstreamPool::provider), "round $round")
        }
    }

    @Test
    fun `a cap named while a pool is being made holds on that pool`() {
        val pools = pools()
        val making = CountDownLatch(1)
        val goOn = CountDownLatch(1)
        val made = CompletableFuture<UpstreamPool>()
        val _ = thread {
            made.complete(
                pools.of("box", box, ready) {
                    making.countDown()
                    goOn.await(WITHIN_S, TimeUnit.SECONDS)
                    emptyMap()
                },
            )
        }
        check(making.await(WITHIN_S, TimeUnit.SECONDS)) { "the pool's first check never started" }
        val capping = thread { pools.capEach(1) }
        // Naming the cap either ends while the pool is still being made, or waits for it.
        val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(WITHIN_S)
        while (capping.state != Thread.State.TERMINATED && capping.state != Thread.State.BLOCKED) {
            check(System.nanoTime() < deadline) { "naming the cap neither ended nor waited: ${capping.state}" }
            LockSupport.parkNanos(TimeUnit.MILLISECONDS.toNanos(1))
        }
        goOn.countDown()
        capping.join()

        val pool = made.get(WITHIN_S, TimeUnit.SECONDS)
        assertNotNull(pool.lease())
        assertNull(pool.lease(), "a second turn was placed on a server capped at one")
    }
}

private const val HEADS = 8
private const val ROUNDS = 10

// Nothing here waits this long unless the test is failing.
private const val WITHIN_S = 20L
