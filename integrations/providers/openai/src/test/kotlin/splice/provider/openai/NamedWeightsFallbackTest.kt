// A turn that names its weights, on a head that would move it to another model (docs/specs/server-mode.md, "Named
// weights"). Every login of the head is held for the model the turn asks for, and one could serve another: an ordinary
// turn goes on under that other model. A turn that names its weights is asked for as it came, once, and what comes back
// is given only when it proves them. Real HTTP on loopback; the digests and words are invented.
package splice.provider.openai

import com.sun.net.httpserver.HttpServer
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import splice.core.auth.AuthDescription
import splice.core.auth.Credentials
import splice.core.auth.RefreshableAuthProvider
import splice.core.model.ModelCatalog
import splice.core.model.ModelEntry
import splice.core.turn.WatchdogBudget
import splice.core.usage.PlanLimit
import splice.core.usage.QuotaSnapshot
import splice.core.util.WallClock
import splice.dialect.chat.ChatQuirks
import splice.dialect.chat.OpenAiChatProvider
import splice.head.HeadServer
import splice.head.awaitListening
import splice.head.headDeps
import splice.head.quotaFor
import splice.upstream.ProviderLocations
import splice.upstream.ProviderName
import splice.upstream.ProviderTuning
import splice.upstream.codemode.ProcessElapsedNow
import splice.upstream.credentials.AccountPool
import splice.upstream.credentials.AccountQuotaSource
import splice.upstream.credentials.PoolAccount
import splice.upstream.retry.RateLimitCooldown
import java.net.InetSocketAddress
import java.net.URI
import java.net.http.HttpClient
import java.net.http.HttpRequest
import java.net.http.HttpResponse
import java.nio.file.Path
import java.util.concurrent.CopyOnWriteArrayList
import kotlin.time.Duration.Companion.seconds

private const val ASKED_MODEL = "asked-model"
private const val ROOMY_MODEL = "roomy-model"
private const val SAID_WORDS = "invented-words"
private const val MOVES = "goes on under a model that has room"
private const val DAY_SECONDS = 86_400L
private val named = "a".repeat(64)
private val others = "b".repeat(64)

private class PoolLogin(private val token: String) : RefreshableAuthProvider {
    override suspend fun credentials(): Credentials = Credentials.Bearer(token, token)
    override suspend fun refresh(): Credentials = credentials()
    override suspend fun describe(): AuthDescription = AuthDescription(true, "test")
}

class NamedWeightsFallbackTest {
    @TempDir lateinit var tmp: Path

    /** One call as the model server got it: the model it names and the digest beside it. */
    private data class Sent(val model: String, val pin: String?)

    private val sent = CopyOnWriteArrayList<Sent>()

    /** The weights the server reports. */
    @Volatile private var reports = named

    /** Whether the server refuses every call with a limit of five days. */
    @Volatile private var limits = false

    private val server = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0).apply {
        createContext("/") { exchange ->
            val body = Json.parseToJsonElement(exchange.requestBody.readAllBytes().decodeToString()).jsonObject
            sent += Sent(
                body.getValue("model").jsonPrimitive.content,
                exchange.requestHeaders.getFirst("X-Torad-Requested-Model-SHA256"),
            )
            val limited = limits
            val stamp = """{"execution":"rehearsal","model":"$reports","instance":"gpu-a","generation":1,""" +
                """"weakest_basis":"load","attestation":"${"c".repeat(64)}"}"""
            val answer = if (limited) {
                """{"error":{"message":"Too many requests.","type":"rate_limit_error"}}"""
            } else {
                """data: {"stamp":$stamp,"choices":[{"delta":{"content":"$SAID_WORDS"},"finish_reason":"stop"}]}""" +
                    "\n\ndata: [DONE]\n\n"
            }.toByteArray()
            exchange.responseHeaders.add("Content-Type", if (limited) "application/json" else "text/event-stream")
            if (limited) exchange.responseHeaders.add("Retry-After", "${5 * DAY_SECONDS}")
            exchange.sendResponseHeaders(if (limited) 429 else 200, answer.size.toLong())
            exchange.responseBody.use { it.write(answer) }
        }
        start()
    }

    private val cooldowns = listOf("first", "second").associateWith { RateLimitCooldown(ProcessElapsedNow()) }

    private val pool = AccountPool(
        cooldowns.map { (label, cooldown) ->
            PoolAccount(
                label = label,
                primary = label == "first",
                auth = PoolLogin("$label-login"),
                quota = object : AccountQuotaSource {
                    override fun snapshot(): QuotaSnapshot? = null
                    override val held: Boolean get() = false
                },
                cooldown = cooldown,
                credentialPresent = true,
            )
        },
        WallClock(System::currentTimeMillis),
    )

    private val head by lazy {
        HeadServer(
            provider = OpenAiChatProvider(
                tuning = ProviderTuning(
                    name = ProviderName(key = "box", label = "box"),
                    catalog = ModelCatalog(
                        discoveryPrefix = "claude-box--",
                        models = listOf(ASKED_MODEL, ROOMY_MODEL).map { ModelEntry(it, it, contextWindow = 128_000) },
                        defaultContextWindow = 128_000,
                    ),
                    pinnedModel = ASKED_MODEL,
                    auth = PoolLogin("head-login"),
                    locations = ProviderLocations(baseUrl = "http://127.0.0.1:${server.address.port}"),
                    watchdog = WatchdogBudget(5.seconds, 3.seconds, 30.seconds),
                ),
                quirks = ChatQuirks(providerTag = "box"),
                stampsModel = true,
            ),
            listenPort = 0,
            deps = headDeps(tmp).copy(quotaBundle = quotaFor(null, pool)),
        )
    }
    private val http = HttpClient.newHttpClient()

    @BeforeEach
    fun start() {
        runBlocking { head.start() }
        awaitListening(head.port)
    }

    @AfterEach
    fun stop() {
        runBlocking { head.stop() }
        server.stop(0)
        http.shutdownNow()
    }

    private fun holdAskedModel(label: String, days: Long) = cooldowns.getValue(label).planHold.hold(
        PlanLimit("seven_day", System.currentTimeMillis() / 1_000 + days * DAY_SECONDS, model = ASKED_MODEL),
    ) {}

    private fun turn(pin: String?, streamed: Boolean): HttpResponse<String> {
        val body = """{"model":"$ASKED_MODEL","stream":$streamed,"max_tokens":16,""" +
            """"messages":[{"role":"user","content":"hi"}]}"""
        val request = HttpRequest.newBuilder(URI.create("http://127.0.0.1:${head.port}/v1/messages"))
            .header("Content-Type", "application/json")
            .header("Authorization", "Bearer test-inference-token")
            .apply { pin?.let { header("X-Torad-Requested-Model-SHA256", it) } }
            .POST(HttpRequest.BodyPublishers.ofString(body))
            .build()
        return http.send(request, HttpResponse.BodyHandlers.ofString())
    }

    /** A turn sent while every login is held for the model it asks for. An answered turn ends that hold, so each call
     *  renews it. */
    private fun heldTurn(pin: String?, streamed: Boolean): HttpResponse<String> {
        cooldowns.keys.forEach { holdAskedModel(it, days = 5) }
        sent.clear()
        return turn(pin, streamed)
    }

    @Test
    fun `a turn that names its weights is never moved to a model with room, and is asked for once`() {
        for (streamed in listOf(true, false)) {
            reports = named
            assertEquals(200, heldTurn(pin = null, streamed).statusCode())
            assertEquals(listOf(Sent(ROOMY_MODEL, null)), sent.toList(), "an ordinary turn moves: streamed=$streamed")

            val proved = heldTurn(named, streamed)
            assertEquals(200, proved.statusCode(), proved.body())
            assertTrue(SAID_WORDS in proved.body(), proved.body())
            assertEquals(listOf(Sent(ASKED_MODEL, named)), sent.toList(), "streamed=$streamed")

            reports = others
            val withheld = heldTurn(named, streamed)
            assertEquals(502, withheld.statusCode(), withheld.body())
            assertTrue("model_mismatch" in withheld.body(), withheld.body())
            assertFalse(SAID_WORDS in withheld.body(), withheld.body())
            assertEquals(listOf(Sent(ASKED_MODEL, named)), sent.toList(), "no second call: streamed=$streamed")
        }
    }

    @Test
    fun `a limit met on the way does not promise a turn that names its weights another model`() {
        holdAskedModel("second", days = 6)
        limits = true
        val ordinary = turn(pin = null, streamed = false)
        assertTrue(MOVES in ordinary.body(), ordinary.body())

        sent.clear()
        val pinned = turn(named, streamed = false)
        assertEquals(429, pinned.statusCode(), pinned.body())
        assertFalse(MOVES in pinned.body(), pinned.body())
        assertEquals(listOf("unknown"), pinned.headers().allValues("X-Torad-Served-Model-SHA256"))
        assertEquals(listOf(Sent(ASKED_MODEL, named)), sent.toList(), "one call, for the named weights")
    }
}
