// Server mode (docs/specs/server-mode.md, F4): the daemon's pools and their health checks, as the upstream list
// reads them. Each server is asked `/health` when its pool is made and again every `health_seconds`; the test stands
// in for the servers and for the clock between checks, so each reading follows from an answer it chose.
package splice.server.pool

import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.JsonPrimitive
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import splice.core.auth.AuthDescription
import splice.core.auth.AuthProvider
import splice.core.auth.Credentials
import splice.core.topology.AuthConfig
import splice.core.topology.Dialect
import splice.core.topology.ModelDiscoveryConfig
import splice.core.topology.ProviderConfig
import splice.core.topology.ServerProbe
import splice.core.topology.ServerUpstreamSource
import splice.core.topology.UpstreamConfig
import splice.core.util.LogSink
import splice.dialect.chat.ChatReadinessProbe
import splice.upstream.Ticker
import splice.upstream.transport.HealthHttp
import splice.upstream.transport.LocalHttp
import splice.upstream.transport.LocalHttpReply
import java.io.IOException
import java.io.UncheckedIOException
import java.nio.file.Files
import java.nio.file.Path

@OptIn(ExperimentalCoroutinesApi::class)
class UpstreamPoolsTest {
    /** What each server's `/health` answers now, by its address: a status, or nothing for one that does not answer. */
    private val answers = mutableMapOf<String, Int?>()
    private val listings = mutableMapOf<String, (Map<String, String>) -> LocalHttpReply>()

    @TempDir
    private lateinit var dir: Path
    private val asked = mutableListOf<String>()
    private val carried = mutableListOf<Map<String, String>>()
    private val waited = mutableListOf<Long>()
    private val nextCheck = Channel<Boolean>(Channel.UNLIMITED)

    private val box = ProviderConfig(
        dialect = Dialect.OPENAI_CHAT,
        auth = AuthConfig(kind = "api-key", env = "BOX_KEY"),
        upstreams = listOf(
            UpstreamConfig("gpu-1", "http://10.0.0.21:8080/v1"),
            UpstreamConfig("gpu-2", "http://10.0.0.22:8080/v1"),
        ),
        healthSeconds = 2,
    )

    /** A completion probe's question and login, which a health check never asks. */
    private val ready = readiness { null }

    private fun readiness(credential: () -> Credentials?) = PoolReadiness(
        ChatReadinessProbe("max_tokens"),
        object : AuthProvider {
            override suspend fun credentials(): Credentials? = credential()

            override suspend fun describe(): AuthDescription = AuthDescription(false, "api-key")
        },
        emptyMap(),
    )

    /** The pools, checking on the test's scheduler: a check runs the moment the test lets the clock tick. */
    private fun TestScope.pools(): UpstreamPools = UpstreamPools(
        scope = backgroundScope,
        log = LogSink { },
        dispatcher = UnconfinedTestDispatcher(testScheduler),
        modelDispatcher = UnconfinedTestDispatcher(testScheduler),
        ticker = Ticker { everyMs ->
            waited += everyMs
            nextCheck.receive()
        },
        http = { _, _ ->
            HealthHttp { headers ->
                LocalHttp { _, url, _ ->
                    if (url.endsWith("/models")) {
                        listings[url]?.invoke(headers)
                    } else {
                        asked += url
                        carried += headers
                        answers[url]?.let { LocalHttpReply(it, "{}") }
                    }
                }
            }
        },
    )

    /** Lets every server's next health check run. */
    private suspend fun tick() = repeat(box.upstreams.size) { nextCheck.send(true) }

    @Test
    fun `each server is asked its health when the pool is made and every health_seconds after, and reads as it said`() =
        runTest {
            answers["http://10.0.0.21:8080/health"] = 200
            answers["http://10.0.0.22:8080/health"] = 503
            val pool = checkNotNull(pools().of("box", box, ready) { emptyMap() })
            assertEquals(listOf("http://10.0.0.21:8080/health", "http://10.0.0.22:8080/health"), asked)
            assertEquals(listOf(true, false), pool.readings().map { it.healthy })
            assertEquals(listOf(2_000L, 2_000L), waited)

            answers["http://10.0.0.21:8080/health"] = null
            answers["http://10.0.0.22:8080/health"] = 204
            tick()
            assertEquals(listOf(false, true), pool.readings().map { it.healthy }, "silence is down, any 2xx is up")
        }

    @Test
    fun `a check carries what a turn carries, as it stands when the check is made`() = runTest {
        var key = "first"
        pools().of("box", box, ready) { mapOf("Authorization" to "Bearer $key") }
        key = "rotated"
        tick()
        val sent = carried.map { it["Authorization"] }
        assertEquals(listOf("Bearer first", "Bearer first", "Bearer rotated", "Bearer rotated"), sent)
    }

    @Test
    fun `a check that could not be made reads the server down, and the next check brings it back`() = runTest {
        answers["http://10.0.0.21:8080/health"] = 200
        answers["http://10.0.0.22:8080/health"] = 200
        var broken = true
        val headers = ServerHeaders {
            if (broken) throw UncheckedIOException(IOException("no key file"))
            emptyMap()
        }
        val pool = checkNotNull(pools().of("box", box, ready, headers))
        assertEquals(listOf(false, false), pool.readings().map { it.healthy })
        broken = false
        tick()
        assertEquals(listOf(true, true), pool.readings().map { it.healthy })
    }

    @Test
    fun `a turn one head of a provider has in flight is in flight for its other head, and each server has one row`() =
        runTest {
            answers["http://10.0.0.21:8080/health"] = 200
            answers["http://10.0.0.22:8080/health"] = 200
            val pools = pools()
            val first = checkNotNull(pools.of("box", box, ready) { emptyMap() })
            val second = checkNotNull(pools.of("box", box, ready) { emptyMap() })

            val turn = checkNotNull(first.lease())
            assertEquals(listOf(1, 0), second.readings().map { it.inflight })
            assertEquals(listOf("gpu-1" to 1, "gpu-2" to 0), rows(pools), "the upstream list has a row for each server")
            turn.release()
            assertEquals(listOf("gpu-1" to 0, "gpu-2" to 0), rows(pools))
        }

    @Test
    fun `a pool made after server mode named its per-upstream cap holds it from its first turn`() = runTest {
        answers["http://10.0.0.21:8080/health"] = 200
        answers["http://10.0.0.22:8080/health"] = 200
        val pools = pools()
        pools.capEach(1)
        val pool = checkNotNull(pools.of("box", box, ready) { emptyMap() })

        val held = listOf(checkNotNull(pool.lease()), checkNotNull(pool.lease()))
        assertNull(pool.lease(), "a turn was placed past inflight_per_upstream on a pool no turn had reserved in")
        assertEquals(listOf(1, 1), pool.readings().map { it.inflight })
        held.forEach { it.release() }
    }

    @Test
    fun `a live start that lifts the per-upstream cap lifts it on the pools already made`() = runTest {
        answers["http://10.0.0.21:8080/health"] = 200
        answers["http://10.0.0.22:8080/health"] = 200
        val pools = pools()
        pools.capEach(1)
        val pool = checkNotNull(pools.of("box", box, ready) { emptyMap() })
        val held = listOf(checkNotNull(pool.lease()), checkNotNull(pool.lease()))
        assertNull(pool.lease())

        pools.capEach(0)
        val third = checkNotNull(pool.lease()) { "the pool kept the cap it was made with" }
        assertEquals(listOf(2, 1), pool.readings().map { it.inflight })
        (held + third).forEach { it.release() }
    }

    @Test
    fun `a provider that is one server has no pool, and no row in the upstream list`() = runTest {
        val pools = pools()
        val one = box.copy(baseUrl = "http://10.0.0.9:8080/v1", upstreams = emptyList())
        assertNull(pools.of("solo", one, ready) { emptyMap() })
        assertEquals(emptyList<Pair<String, Int>>(), rows(pools))
    }

    @Test
    fun `dynamic provider creates an empty pool, probes newly added URLs at once, and cancels old probe loops`() =
        runTest {
            val pools = pools()
            pools.configure(ServerProbe(), null, dynamic = setOf("dyn"))
            val dynamicProvider = box.copy(baseUrl = "", upstreams = emptyList())
            val pool = checkNotNull(pools.of("dyn", dynamicProvider, ready) { emptyMap() })
            assertEquals(emptyList<UpstreamConfig>(), pool.upstreams)
            assertEquals(emptyList<String>(), asked)

            answers["http://10.0.0.21:8080/health"] = 200
            answers["http://10.0.0.22:8080/health"] = 200
            pools.update(
                "dyn",
                listOf(
                    UpstreamConfig("gpu-1", "http://10.0.0.21:8080/v1"),
                    UpstreamConfig("gpu-2", "http://10.0.0.22:8080/v1"),
                ),
            )
            assertEquals(listOf("http://10.0.0.21:8080/health", "http://10.0.0.22:8080/health"), asked)
            assertEquals(listOf(true, true), pool.readings().map { it.healthy })

            // Replace gpu-1's URL and drop gpu-2: new gpu-1 is probed immediately, old loops are cancelled.
            asked.clear()
            answers["http://10.0.0.99:8080/health"] = 200
            answers["http://10.0.0.21:8080/health"] = 503
            pools.update("dyn", listOf(UpstreamConfig("gpu-1", "http://10.0.0.99:8080/v1")))
            assertEquals(listOf("http://10.0.0.99:8080/health"), asked)
            assertEquals(listOf(true), pool.readings().map { it.healthy })

            // Next tick only probes the active URL, never the cancelled old URLs.
            asked.clear()
            nextCheck.send(true)
            assertEquals(listOf("http://10.0.0.99:8080/health"), asked)
        }

    @Test
    fun `validated directory members give a head-free pool its own ordered models and eligible servers`() = runTest {
        val pools = pools()
        pools.configure(ServerProbe(), dir, dynamic = setOf("box"))
        val provider = box.copy(upstreams = emptyList(), modelsUrl = "http://unused.invalid/v1/models")
        val first = box.upstreams[0]
        val second = box.upstreams[1]
        val key = "initial"
        answers[first.healthUrl] = 200
        answers[second.healthUrl] = 200
        listings["${first.base}/models"] = { headers ->
            if (headers["Authorization"] == "Bearer $key") {
                LocalHttpReply(200, """{"data":[{"id":"shared","owned_by":"first"},{"id":"alpha"}]}""")
            } else {
                LocalHttpReply(401, "")
            }
        }
        listings["${second.base}/models"] = {
            LocalHttpReply(200, """{"models":[{"id":"beta"},{"id":"shared","owned_by":"second"}]}""")
        }

        val source = dir.resolve("members.json")
        Files.writeString(source, membersJson(first, second))
        val poll = UpstreamDirectoryPoll("box", ServerUpstreamSource(file = "members.json"), dir, pools, LogSink {})
        try {
            poll.refresh()
            pools.of("box", provider, readiness { Credentials.Bearer(key) }) { emptyMap() }
            val initial = checkNotNull(pools.modelSnapshot("box"))
            assertEquals(listOf("shared", "alpha", "beta"), initial.models.map { it.id })
            assertEquals(JsonPrimitive("first"), initial.models.first().fields["owned_by"])
            assertEquals(listOf(first, second), initial.eligibleMembers("shared").map { it.config })

            Files.writeString(source, membersJson(second, first))
            poll.refresh()
            val reordered = checkNotNull(pools.modelSnapshot("box"))
            assertEquals(listOf("beta", "shared", "alpha"), reordered.models.map { it.id })
            assertEquals(JsonPrimitive("second"), reordered.models[1].fields["owned_by"])
            assertEquals(initial.eligibleMembers("shared").reversed(), reordered.eligibleMembers("shared"))

            Files.writeString(source, "{bad update")
            poll.refresh()
            assertEquals(reordered, pools.modelSnapshot("box"))

            Files.writeString(source, membersJson(second))
            poll.refresh()
            val removed = checkNotNull(pools.modelSnapshot("box"))
            assertEquals(listOf("beta", "shared"), removed.models.map { it.id })
            assertTrue(removed.eligibleMembers("alpha").isEmpty())
        } finally {
            poll.close()
        }
    }

    @Test
    fun `model refresh retains known rows only for this checked ready period`() = runTest {
        val pools = pools()
        val member = box.upstreams.first()
        val provider = box.copy(upstreams = listOf(member))
        val url = "${member.base}/models"
        answers[member.healthUrl] = 200
        listings[url] = { LocalHttpReply(200, """{"data":[{"id":"old"}]}""") }
        pools.of("box", provider, ready) { emptyMap() }
        assertEquals("old", checkNotNull(pools.modelSnapshot("box")).models.single().id)

        listings[url] = { LocalHttpReply(200, """{"data":[{"not":"a model"}]}""") }
        advanceTimeBy(60_000)
        runCurrent()
        val kept = checkNotNull(pools.modelSnapshot("box")).members.single()
        assertTrue(kept.probe.ready)
        assertEquals(listOf("old"), kept.models?.map { it.id })

        answers[member.healthUrl] = 503
        nextCheck.send(true)
        val down = checkNotNull(pools.modelSnapshot("box")).members.single()
        assertFalse(down.probe.healthy)
        assertNull(down.models)

        answers[member.healthUrl] = 200
        nextCheck.send(true)
        val recovered = checkNotNull(pools.modelSnapshot("box"))
        assertTrue(recovered.members.single().probe.ready)
        assertNull(recovered.members.single().models, "a new ready period cannot inherit the old roster")
        assertNull(recovered.translatedCandidates("old"), "an unobserved member cannot prove the model is absent")

        listings[url] = { LocalHttpReply(200, """{"data":[]}""") }
        advanceTimeBy(60_000)
        runCurrent()
        val empty = checkNotNull(pools.modelSnapshot("box"))
        assertEquals(emptyList<String>(), empty.members.single().models?.map { it.id })
        assertTrue(empty.translatedCandidates("old")?.isEmpty == true)
    }

    @Test
    fun `a ready server whose first model lists fail is asked again within seconds, then once a minute`() = runTest {
        val pools = pools()
        val member = box.upstreams.first()
        val url = "${member.base}/models"
        answers[member.healthUrl] = 200
        var lists = 0
        listings[url] = {
            lists++
            if (lists < 3) LocalHttpReply(503, "") else LocalHttpReply(200, """{"data":[{"id":"ready"}]}""")
        }
        pools.of("box", box.copy(upstreams = listOf(member)), ready) { emptyMap() }
        assertNull(checkNotNull(pools.modelSnapshot("box")).members.single().models)

        advanceTimeBy(10_000)
        runCurrent()
        assertEquals(listOf("ready"), checkNotNull(pools.modelSnapshot("box")).models.map { it.id })

        advanceTimeBy(59_000)
        runCurrent()
        assertEquals(3, lists, "a member with a list is asked once a minute")
    }

    @Test
    fun `explicitly disabled discovery leaves checked health and no automatic model request`() = runTest {
        val pools = pools()
        val member = box.upstreams.first()
        val provider = box.copy(
            upstreams = emptyList(),
            discovery = ModelDiscoveryConfig(exclude = listOf("*")),
        )
        pools.configure(ServerProbe(), dir, dynamic = setOf("box"))
        answers[member.healthUrl] = 200
        var listed = false
        listings["${member.base}/models"] = {
            listed = true
            LocalHttpReply(200, """{"data":[{"id":"must-not-be-published"}]}""")
        }
        pools.update("box", listOf(member))
        val pool = checkNotNull(pools.of("box", provider, ready) { emptyMap() })
        advanceTimeBy(60_000)
        runCurrent()
        val observed = checkNotNull(pools.modelSnapshot("box")).members.single()
        assertTrue(observed.probe.ready)
        assertNull(observed.models)
        assertFalse(listed)
        val legacy = checkNotNull(pool.lease())
        assertEquals(member.name, legacy.name)
        legacy.release()
    }

    private fun membersJson(vararg members: UpstreamConfig): String = members.joinToString(",", "[", "]") {
        """{"name":"${it.name}","url":"${it.url}"}"""
    }

    /** The upstream list as it reads now: each row's server and the turns in flight on it. */
    private fun rows(pools: UpstreamPools): List<Pair<String, Int>> =
        pools.all().flatMap { it.readings() }.map { it.name to it.inflight }
}
