// NEW: 2026-09-22 — the daemon's half of model discovery: what a head's endpoint answer becomes, and
// the list kept across starts for when the endpoint does not answer. The local opt-in is also
// exercised against a loopback model endpoint.
package splice.models.discovery

import com.sun.net.httpserver.HttpServer
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import splice.core.model.DiscoveredModel
import splice.core.model.LongContextRates
import splice.core.model.ModelRates
import splice.core.topology.AuthConfig
import splice.core.topology.Dialect
import splice.core.topology.ModelDiscoveryConfig
import splice.core.topology.ProviderConfig
import splice.core.util.EnvReader
import splice.models.list.ModelCredentialSource
import splice.models.list.ModelList
import splice.models.list.ProbedProvider
import splice.models.list.RosterMiss
import splice.models.list.UpstreamRoster
import splice.models.list.UpstreamRosterParser
import splice.storage.config.StatePaths
import java.net.InetSocketAddress
import java.nio.file.Files
import java.nio.file.Path

private const val LIST_URL = "https://api.example.test/v1/models"

class ModelDiscoveryTest {

    private val env = EnvReader { null }
    private val credentialReads = mutableListOf<String>()
    private val credentials = ModelCredentialSource { _, key, _ -> "key-abc".also { credentialReads += key } }
    private val discovery = ModelDiscovery(credentials)

    private val remote = ProviderConfig(
        dialect = Dialect.OPENAI_CHAT,
        baseUrl = "https://api.example.test/v1",
        auth = AuthConfig("api-key", env = "TEST_API_KEY"),
    )

    /** What the probe hands discovery for [body] — the real parser, no socket. */
    private fun answered(body: String): Discovery =
        discovery.answer(ProbedProvider("test", remote, LIST_URL, UpstreamRosterParser().parse(body, LIST_URL)))

    @Test
    fun `a published list becomes the models that can run a turn`() {
        val body = """
            {"data":[
              {"id":"m-chat","display_name":"Chat","context_length":256000,"aliases":["m-chat-latest"]},
              {"id":"m-image","output_modalities":["image"]},
              {"slug":"m-hidden","visibility":"hide"}
            ]}
        """.trimIndent()
        val found = answered(body)
        assertTrue(found is Discovery.Found, "got $found")
        found as Discovery.Found
        assertEquals(LIST_URL, found.url)
        val model = found.models.single()
        assertEquals("m-chat", model.id)
        assertEquals("Chat", model.label)
        assertEquals(256_000L, model.contextWindow)
        assertEquals(listOf("m-chat-latest"), model.aliases)
        assertEquals(2, found.ruledOut, "the image and hidden rows are counted, so daemon.log can say so")
    }

    @Test
    fun `member list facts keep endpoint order, metadata and the same usable filter as discovery`() {
        val wire = """{"data":[{"id":"image","output_modalities":["image"]},
            {"id":"new","display_name":"New Model","aliases":["new-latest"],"context_length":64000},
            {"id":"another"}]}"""
        val projected = ModelList.discoveryModels(checkNotNull(ModelList.rows(wire, Dialect.OPENAI_CHAT)))
        val discovered = (answered(wire) as Discovery.Found).models
        assertEquals(listOf("new", "another"), projected.map { it.id })
        assertEquals(discovered, projected)
        assertEquals("New Model", projected.first().label)
        assertEquals(64000L, projected.first().contextWindow)
    }

    @Test
    fun `the backend maximum survives discovery and the kept roster`(@TempDir tmp: Path) {
        val found = answered(
            """{"models":[{"slug":"synthetic-model","context_window":272000,"max_context_window":872000}]}""",
        ) as Discovery.Found
        val model = found.models.single()
        assertEquals(272_000L, model.contextWindow)
        assertEquals(872_000L, model.maxContextWindow)
        val cache = RosterCache(StatePaths(baseOverride = tmp))
        cache.write("test", found)
        assertEquals(KeptRoster.Kept(found.models), cache.read("test", remote))
    }

    @Test
    fun `an unreadable or unpublished list is unavailable, and names where it asked`() {
        val garbled = answered("<html>sign in</html>")
        assertTrue(garbled is Discovery.Unavailable, "got $garbled")
        assertEquals(LIST_URL, (garbled as Discovery.Unavailable).url)
        val noList = UpstreamRoster.Unpublished("no list", RosterMiss.CREDENTIAL)
        val unpublished = ProbedProvider("test", remote, LIST_URL, noList)
        assertEquals(Discovery.Unavailable(LIST_URL, "no list", RosterMiss.CREDENTIAL), discovery.answer(unpublished))
    }

    @Test
    fun `a local runtime is not asked`() {
        val local = remote.copy(baseUrl = "http://127.0.0.1:8099/v1")
        val answer = discovery.discover("test", local, env)
        assertTrue(answer is Discovery.Unavailable)
        assertNull((answer as Discovery.Unavailable).url)
        assertEquals(RosterMiss.NOT_ASKED, answer.miss, "only a change to splice.toml asks it")
        assertTrue(credentialReads.isEmpty(), "a local runtime's list names a file, so nothing is asked of it")
    }

    @Test
    fun `opted-in local discovery reads vendor ids through the same endpoint as hosted discovery`() {
        val server = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
        server.createContext("/v1/models") { request ->
            val body = """{"data":[{"id":"endpoint-model"}]}""".encodeToByteArray()
            request.sendResponseHeaders(200, body.size.toLong())
            request.responseBody.use { it.write(body) }
        }
        server.start()
        try {
            val local = remote.copy(baseUrl = "http://127.0.0.1:${server.address.port}/v1")
            val explicit = local.copy(discovery = ModelDiscoveryConfig(local = true))
            val picker = local.copy(picker = true)
            for (provider in listOf(explicit, picker)) {
                val found = discovery.discover("test", provider, env) as Discovery.Found
                assertEquals(listOf("endpoint-model"), found.models.map { it.id })
            }
            val off = picker.copy(discovery = ModelDiscoveryConfig(local = false))
            assertTrue(discovery.discover("test", off, env) is Discovery.Unavailable)
        } finally {
            server.stop(0)
        }
    }

    @Test
    fun `a hosted declared-only catalog still reads the service tiers its runtime uses`() {
        val server = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
        server.createContext("/models") { request ->
            val body = """{"data":[{"id":"endpoint-model","service_tiers":[{"id":"priority","name":"Fast"}]}]}"""
                .encodeToByteArray()
            request.sendResponseHeaders(200, body.size.toLong())
            request.responseBody.use { it.write(body) }
        }
        server.start()
        try {
            val hosted = remote.copy(
                modelsUrl = "http://127.0.0.1:${server.address.port}/models",
                discovery = ModelDiscoveryConfig(exclude = listOf("*")),
            )
            assertFalse(hosted.discovery.admits("endpoint-model"))
            val found = discovery.discover("test", hosted, env) as Discovery.Found
            assertEquals(listOf("priority"), found.metadata.single().serviceTiers.map { it.id })
        } finally {
            server.stop(0)
        }
    }

    @Test
    fun `the kept list round-trips, and only for the url that produced it`(@TempDir tmp: Path) {
        val cache = RosterCache(StatePaths(baseOverride = tmp))
        val models = listOf(DiscoveredModel("m-chat", "Chat", 256_000, listOf("m-chat-latest")), DiscoveredModel("m-2"))
        assertEquals(KeptRoster.None, cache.read("test", remote), "nothing kept yet")
        cache.write("test", Discovery.Found(LIST_URL, models))
        assertEquals(KeptRoster.Kept(models), cache.read("test", remote))
        // A moved endpoint is a different endpoint: its old answer says nothing about the new one.
        val moved = cache.read("test", remote.copy(modelsUrl = "https://elsewhere.test/models"))
        assertEquals(KeptRoster.OtherUrl(LIST_URL), moved, "and the line names the endpoint the kept list came from")
        assertEquals(KeptRoster.None, cache.read("other-head", remote), "each head keeps its own list")
    }

    @Test
    fun `only the lists the providers are asked with now stay on disk`(@TempDir tmp: Path) {
        val paths = StatePaths(baseOverride = tmp)
        val cache = RosterCache(paths)
        val found = Discovery.Found(LIST_URL, listOf(DiscoveredModel("m-chat")))
        val current = discovery.cacheKeys("test", remote, env).single()
        val orphan = discovery.cacheKeys("test", remote.copy(modelsUrl = "https://removed.test/models"), env).single()
        listOf(current, orphan, "test").forEach { cache.write(it, found) }
        Files.writeString(tmp.resolve("gateway-models.json"), "{}")

        cache.retain(setOf(current))
        val left = Files.list(tmp).use { files ->
            files.map { it.fileName.toString() }.filter { it.endsWith("-models.json") }.sorted().toList()
        }
        val expected = listOf(current, "test").map { paths.modelRosterFile(it).fileName.toString() }
        assertEquals((expected + "gateway-models.json").sorted(), left, "per-head lists and other state files stay")
    }

    // V4-438: the card the endpoint lists rides the same answer, so the catalog can price the model.
    @Test
    fun `a listed price reaches the discovered model, and a model with no price stays without a card`() {
        val body = """
            {"data":[
              {"id":"m-priced","pricing":{"prompt":"0.000002","completion":"0.00001"}},
              {"id":"m-router","pricing":{"prompt":"-1","completion":"-1"}}
            ]}
        """.trimIndent()
        val found = answered(body) as Discovery.Found
        val card = ModelRates(input = 2.0, cacheRead = 2.0, output = 10.0)
        assertEquals(listOf("m-priced", "m-router"), found.models.map { it.id })
        assertEquals(listOf(card, null), found.models.map { it.rates })
    }

    @Test
    fun `a kept list keeps each model's listed card, tier and all`(@TempDir tmp: Path) {
        val cache = RosterCache(StatePaths(baseOverride = tmp))
        val tiered = ModelRates(
            input = 2.0,
            cacheRead = 0.2,
            output = 10.0,
            cacheWrite = 2.5,
            longContext = LongContextRates(272_000, input = 4.0, cacheRead = 0.4, output = 15.0, cacheWrite = 5.0),
        )
        val models = listOf(DiscoveredModel("m-tiered", rates = tiered), DiscoveredModel("m-plain"))
        cache.write("test", Discovery.Found(LIST_URL, models))
        assertEquals(KeptRoster.Kept(models), cache.read("test", remote))
    }

    @Test
    fun `a list kept before prices were read still loads, with no card and no runtime metadata`(@TempDir tmp: Path) {
        val paths = StatePaths(baseOverride = tmp)
        Files.createDirectories(paths.modelRosterFile("test").parent)
        Files.writeString(
            paths.modelRosterFile("test"),
            """{"url":"$LIST_URL","models":[{"id":"m-old","label":"Old","context_window":128000}]}""",
        )
        val kept = RosterCache(paths).read("test", remote)
        // The file predates metadata_version, so its picker rows load, and the runtime metadata it never recorded stays
        // unknown rather than read as the rows' defaults.
        assertEquals(KeptRoster.Kept(listOf(DiscoveredModel("m-old", "Old", 128_000)), metadata = emptyList()), kept)
    }

    // 2026-09-23 (review): this read as "nothing kept", and daemon.log said the same for a missing file,
    // a moved endpoint and a corrupt one — three causes with three different fixes.
    @Test
    fun `a kept list that cannot be read says so, and names the file`(@TempDir tmp: Path) {
        val paths = StatePaths(baseOverride = tmp)
        Files.createDirectories(paths.modelRosterFile("test").parent)
        Files.writeString(paths.modelRosterFile("test"), "{not json")
        val kept = RosterCache(paths).read("test", remote)
        assertTrue(kept is KeptRoster.Unreadable, "$kept")
        val reason = (kept as KeptRoster.Unreadable).reason
        assertTrue(reason.contains(paths.modelRosterFile("test").toString()), reason)
        assertFalse(reason.contains("not json"), "a parse error's text can quote the file, so it is withheld")
    }
}
