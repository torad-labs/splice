// A head and the gateway provider it serves under another key ask one endpoint with one credential. Asked once each,
// the two could hold different lists of that endpoint after one refresh (one timed out, the other got a 503), and a
// big list was fetched once per key. These drive the daemon's real roster against a loopback list endpoint whose
// answer changes with every request it is sent, as a priced list does between refreshes: keys that send the same
// request hold one answer, each read its own way, and keys that send another request are each asked.
package splice.app.roster

import com.sun.net.httpserver.HttpServer
import kotlinx.coroutines.runBlocking
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNotEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import splice.app.auth.EndpointModels
import splice.app.provider.ModelRosters
import splice.core.topology.AuthConfig
import splice.core.topology.Dialect
import splice.core.topology.ModelDiscoveryConfig
import splice.core.topology.ProviderConfig
import splice.core.util.EnvReader
import splice.core.util.LogSink
import splice.core.wire.HttpStatus
import splice.storage.config.StatePaths
import java.net.InetSocketAddress
import java.nio.file.Files
import java.nio.file.Path
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicInteger

private const val SHARED_KEY_ENV = "SYNTHETIC_SHARED_KEY"

/** A list endpoint that answers its nth request with one model, `synthetic-n`. */
private class CountingListEndpoint : AutoCloseable {
    private val server = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
    private val sent = AtomicInteger()
    val baseUrl: String get() = "http://127.0.0.1:${server.address.port}/v1"

    init {
        server.createContext("/v1/models") { exchange ->
            val body = """{"data":[{"id":"synthetic-${sent.incrementAndGet()}"}]}""".toByteArray()
            exchange.responseHeaders.add("Content-Type", "application/json")
            exchange.sendResponseHeaders(HttpStatus.OK, body.size.toLong())
            exchange.responseBody.use { it.write(body) }
        }
        server.start()
    }

    override fun close() {
        server.stop(0)
    }
}

class SharedEndpointRosterTest {
    private val lines = CopyOnWriteArrayList<String>()
    private val env = EnvReader { name -> if (name == SHARED_KEY_ENV) "sk-synthetic-shared" else null }

    private fun provider(baseUrl: String) = ProviderConfig(
        dialect = Dialect.OPENAI_CHAT,
        baseUrl = baseUrl,
        auth = AuthConfig("api-key", env = SHARED_KEY_ENV),
        local = false,
    )

    private fun rosters(tmp: Path) =
        ModelRosters(StatePaths(baseOverride = tmp), LogSink { lines += it }, EndpointModels(env))

    private fun ModelRosters.ids(key: String) = forHead(key).map { it.id }

    private fun keptFiles(tmp: Path): List<String> = Files.list(tmp).use { entries ->
        entries.map { it.fileName.toString() }.filter { it.endsWith("-models.json") }.sorted().toList()
    }

    @Test
    fun `keys that send one endpoint the same request hold its one answer, each read its own way`(@TempDir tmp: Path) =
        runBlocking {
            val endpoint = CountingListEndpoint()
            val head = provider(endpoint.baseUrl)
            val gateway = head.copy(discovery = ModelDiscoveryConfig(exclude = listOf("synthetic-*")))
            val keys = mapOf("muse" to head, "claude-muse" to gateway)
            val url = head.rosterUrl
            val rosters = rosters(tmp)

            rosters.resolve(keys)
            assertEquals(listOf("synthetic-1"), rosters.ids("muse"))
            assertEquals(listOf("synthetic-1"), rosters.ids("claude-muse"), "one request, one answer for both keys")
            assertEquals(1, keptFiles(tmp).size, "one kept list on disk for identical requests: ${keptFiles(tmp)}")
            assertTrue("[muse] models: 1 listed at $url\n" in lines, "$lines")
            val filtered = "[claude-muse] models: 1 listed at $url, 1 kept out by its discovery filter\n"
            assertTrue(filtered in lines, "each key reads the answer through its own filter: $lines")

            rosters.resolve(keys)
            assertEquals(listOf("synthetic-2"), rosters.ids("muse"), "the next round asks again")
            assertEquals(listOf("synthetic-2"), rosters.ids("claude-muse"))
            assertEquals(1, keptFiles(tmp).size, "refresh updates the same kept file: ${keptFiles(tmp)}")

            endpoint.close()
            val next = rosters(tmp)
            next.resolve(keys)
            assertEquals(listOf("synthetic-2"), next.ids("muse"), "both keys read the shared kept list on restart")
            assertEquals(listOf("synthetic-2"), next.ids("claude-muse"))
            val kept = lines.filter { "nothing answers at $url" in it && "kept on disk since" in it }
            assertEquals(2, kept.size, "each key says its own fallback: $lines")
        }

    @Test
    fun `keys that send the endpoint another request are each asked and keep separate lists`(@TempDir tmp: Path) =
        runBlocking {
            val endpoint = CountingListEndpoint()
            val head = provider(endpoint.baseUrl)
            val team = head.copy(extraHeaders = mapOf("x-synthetic-plan" to "team"))
            val keys = mapOf("muse" to head, "claude-muse" to team)
            val rosters = rosters(tmp)
            rosters.resolve(keys)
            val museFirst = rosters.ids("muse")
            val teamFirst = rosters.ids("claude-muse")
            assertNotEquals(museFirst, teamFirst, "two requests, two answers")
            assertEquals(setOf("synthetic-1", "synthetic-2"), (museFirst + teamFirst).toSet())
            assertEquals(2, keptFiles(tmp).size, "distinct requests keep distinct files: ${keptFiles(tmp)}")

            endpoint.close()
            val next = rosters(tmp)
            next.resolve(keys)
            assertEquals(museFirst, next.ids("muse"), "each key recovers its own request's kept list")
            assertEquals(teamFirst, next.ids("claude-muse"))
        }

    @Test
    fun `a legacy per-head kept list still loads on an offline start before any request-keyed write`(
        @TempDir tmp: Path,
    ) = runBlocking {
        val endpoint = CountingListEndpoint()
        val head = provider(endpoint.baseUrl)
        endpoint.close()
        val paths = StatePaths(baseOverride = tmp)
        Files.createDirectories(paths.modelRosterFile("muse").parent)
        Files.writeString(
            paths.modelRosterFile("muse"),
            """{"url":"${head.rosterUrl}","models":[{"id":"legacy-model"}]}""",
        )
        val next = rosters(tmp)
        next.resolve(mapOf("muse" to head))
        assertEquals(listOf("legacy-model"), next.ids("muse"))
    }
}
