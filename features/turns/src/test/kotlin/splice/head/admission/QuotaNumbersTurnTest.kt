// NEW: a quota figure that is no number. `NaN` and `Infinity` parse as doubles, in a header and quoted in a quota file,
// so a window could tell Claude Code its share was "NaN", and a refusal whose reset was "Infinity" was read as a plan
// window spent for its whole length. Driven through a real head over a local provider, read off the client's response.
package splice.head.admission

import com.sun.net.httpserver.HttpServer
import io.ktor.client.HttpClient
import io.ktor.client.engine.cio.CIO
import io.ktor.client.request.bearerAuth
import io.ktor.client.request.header
import io.ktor.client.request.post
import io.ktor.client.request.setBody
import io.ktor.client.statement.HttpResponse
import io.ktor.client.statement.bodyAsText
import io.ktor.http.HttpStatusCode
import kotlinx.coroutines.runBlocking
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import splice.core.auth.AuthDescription
import splice.core.auth.Credentials
import splice.core.auth.RefreshableAuthProvider
import splice.core.client.CLIENT_WALL_HEADER
import splice.core.model.ModelCatalog
import splice.core.model.ModelEntry
import splice.core.turn.WatchdogBudget
import splice.dialect.anthropic.PassthroughProvider
import splice.dialect.anthropic.PassthroughQuirks
import splice.head.HeadServer
import splice.head.headDeps
import splice.head.quotaFor
import splice.head.usage.QuotaTracker
import splice.upstream.ProviderLocations
import splice.upstream.ProviderName
import splice.upstream.ProviderTuning
import splice.upstream.Waiter
import splice.upstream.transport.RetryPacing
import splice.upstream.transport.UpstreamClient
import java.net.InetSocketAddress
import java.nio.file.Files
import java.nio.file.Path
import kotlin.time.Duration.Companion.seconds

private const val UNIFIED = "anthropic-ratelimit-unified"
private const val HOUR_S = 3_600L
private const val WEEK_S = 7 * 24 * HOUR_S

// Too short to hold any limit, so a limit is handed to the client rather than held.
private const val SHORT_WALL_MS = 10_000L

class QuotaNumbersTurnTest {
    @TempDir
    lateinit var directory: Path

    private val now = System.currentTimeMillis() / 1_000

    @Test
    fun `a share the quota file holds as no number is not sent to the client`() = runBlocking {
        Files.writeString(
            directory.resolve("quota.json"),
            """{"five_hour":{"used_percent":"Infinity"},"seven_day":{"used_percent":14.0},""" +
                """"updated_at":${now * 1_000}}""",
        )
        val told = NumbersRig(directory, HttpStatusCode.OK, emptyMap()).turns(1)

        assertEquals("0.1400", told.headers["$UNIFIED-7d-utilization"])
        assertNull(told.headers["$UNIFIED-5h-utilization"])
    }

    @Test
    fun `a share or reset the provider sends as no number is not passed on`() = runBlocking {
        val sent = mapOf(
            "$UNIFIED-5h-utilization" to "NaN",
            "$UNIFIED-7d-utilization" to "0.5",
            "$UNIFIED-7d-reset" to "Infinity",
        )
        val told = NumbersRig(directory, HttpStatusCode.OK, sent).turns(2)

        assertEquals("0.5000", told.headers["$UNIFIED-7d-utilization"], "the window beside it still reads")
        assertNull(told.headers["$UNIFIED-5h-utilization"])
        val reset = checkNotNull(told.headers["$UNIFIED-7d-reset"]).toLong()
        assertTrue(reset in now..now + WEEK_S + HOUR_S, "no reset: the end of the window from now, not $reset")
    }

    @Test
    fun `a refusal naming no real window or reset is told by its Retry-After`() = runBlocking {
        val refusals = listOf("seven_daylight" to "${now + 24 * HOUR_S}", "five_hour" to "Infinity")
        for ((claim, reset) in refusals) {
            val sent = mapOf(
                "$UNIFIED-status" to "rejected",
                "$UNIFIED-representative-claim" to claim,
                "$UNIFIED-reset" to reset,
                "retry-after" to "90",
            )
            val told = NumbersRig(directory.resolve(claim), HttpStatusCode.TooManyRequests, sent).turns(1)

            assertEquals(HttpStatusCode.TooManyRequests, told.status, claim)
            val wait = checkNotNull(told.headers["retry-after"]).toLong()
            assertTrue(wait in 1L..90L, "$claim, reset $reset: the client was told to wait $wait s")
        }
    }
}

/** A real head over a local provider that gives every request [status] with [headers]. */
private class NumbersRig(directory: Path, status: HttpStatusCode, headers: Map<String, String>) {
    private val provider = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0).apply {
        createContext("/v1/messages") { request ->
            request.requestBody.use { it.readBytes() }
            headers.forEach { (name, value) -> request.responseHeaders.add(name, value) }
            val served = status == HttpStatusCode.OK
            request.responseHeaders.add("Content-Type", if (served) "text/event-stream" else "application/json")
            val bytes = (if (served) SERVED else REFUSED).toByteArray()
            request.sendResponseHeaders(status.value, bytes.size.toLong())
            request.responseBody.use { it.write(bytes) }
        }
        start()
    }
    private val providerClient = HttpClient(CIO)
    private val client = HttpClient(CIO)
    private val head = HeadServer(
        PassthroughProvider(
            ProviderTuning(
                name = ProviderName(key = "synthetic", label = "synthetic"),
                catalog = ModelCatalog(
                    discoveryPrefix = "synthetic--",
                    models = listOf(ModelEntry("model", "Synthetic", contextWindow = 200_000)),
                    defaultContextWindow = 200_000,
                ),
                pinnedModel = "model",
                auth = OwnLogin,
                locations = ProviderLocations(baseUrl = "http://127.0.0.1:${provider.address.port}"),
                watchdog = WatchdogBudget(10.seconds, 10.seconds, 30.seconds),
            ),
            PassthroughQuirks(providerTag = "synthetic"),
        ),
        listenPort = 0,
        deps = headDeps(
            tmp = Files.createDirectories(directory),
            upstream = UpstreamClient(
                totalTimeoutMs = 30_000,
                client = providerClient,
                pacing = RetryPacing(waiter = Waiter { }),
            ),
        ).copy(quotaBundle = quotaFor(QuotaTracker(directory.resolve("quota.json")), null)),
    )

    /** Runs [count] turns, one after another, and answers with the last one's response. */
    suspend fun turns(count: Int): HttpResponse {
        head.start()
        try {
            repeat(count - 1) { turn() }
            return turn()
        } finally {
            head.stop()
            client.close()
            providerClient.close()
            provider.stop(0)
        }
    }

    private suspend fun turn(): HttpResponse = client.post("http://127.0.0.1:${head.port}/v1/messages") {
        bearerAuth("test-inference-token")
        header(CLIENT_WALL_HEADER, SHORT_WALL_MS.toString())
        header("Content-Type", "application/json")
        setBody(
            """{"model":"synthetic--model","stream":true,"max_tokens":16,""" +
                """"messages":[{"role":"user","content":"synthetic"}]}""",
        )
    }.also { it.bodyAsText() }
}

private object OwnLogin : RefreshableAuthProvider {
    override suspend fun credentials(): Credentials = Credentials.Bearer("synthetic-token", "synthetic-account")
    override suspend fun refresh(): Credentials = credentials()
    override suspend fun describe(): AuthDescription = AuthDescription(true, "synthetic")
}

private const val REFUSED = """{"type":"error","error":{"type":"rate_limit_error","message":"slow down"}}"""
private val SERVED = listOf(
    """{"type":"message_start","message":{"id":"msg_synthetic","type":"message",""" +
        """"role":"assistant","model":"model","usage":{"input_tokens":1,"output_tokens":0}}}""",
    """{"type":"content_block_start","index":0,"content_block":{"type":"text","text":""}}""",
    """{"type":"content_block_delta","index":0,"delta":{"type":"text_delta","text":"served"}}""",
    """{"type":"content_block_stop","index":0}""",
    """{"type":"message_delta","delta":{"stop_reason":"end_turn"},"usage":{"output_tokens":1}}""",
    """{"type":"message_stop"}""",
).joinToString("\n\n", postfix = "\n\n") { event ->
    val kind = event.substringAfter("\"type\":\"").substringBefore('"')
    "event: $kind\ndata: $event"
}
