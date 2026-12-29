// A head that forwards its callers' credentials sees a new token with every renewal, for as long as the daemon runs.
// What it keeps for each is let go once nothing the provider said of it stands and no send carries it. A refusal that
// still stands is kept, and so is what a send under way learns after its token was otherwise forgotten.
package splice.upstream.transport

import com.sun.net.httpserver.HttpServer
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.async
import kotlinx.coroutines.runBlocking
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Test
import splice.core.auth.AuthDescription
import splice.core.auth.CredentialKey
import splice.core.auth.Credentials
import splice.core.auth.RefreshableAuthProvider
import splice.core.util.ElapsedClock
import splice.upstream.failure.Replies
import splice.upstream.retry.UpstreamCooldowns
import java.net.InetSocketAddress
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicLong
import splice.upstream.testing.OpenAiTestReplies as OpenAiReplies

private const val CARRIER = "x-api-key"
private const val REFUSED = "synthetic-refused"
private const val SLOW = "synthetic-slow"
private const val HELD_MS = 60_000L
private const val RENEWALS = 20
private const val COLLECTIONS = 20
private const val LIMIT = """{"type":"error","error":{"type":"rate_limit_error","message":"synthetic refusal"}}"""

class ForwardedCredentialForgottenTest {
    @Test
    fun `an idle token is forgotten, a refused one is kept while its hold stands, and a sending one stays itself`() {
        val now = AtomicLong()
        val cooldowns = UpstreamCooldowns(ElapsedClock { now.get() })
        LimitingUpstream().use { upstream ->
            val http = UpstreamTransport().defaultClient(HELD_MS)
            val client = UpstreamClient(
                totalTimeoutMs = HELD_MS,
                client = http,
                pacing = RetryPacing(waiter = RecordingWaiter()),
                clock = ElapsedClock { now.get() },
                cooldowns = cooldowns,
            )
            http.use {
                runBlocking {
                    upstream.refuses(client, REFUSED)
                    val sending = async { upstream.refuses(client, SLOW) }
                    upstream.slowArrived.await()
                    val renewed = List(RENEWALS) { "synthetic-renewed-$it" }
                    renewed.forEach { assertEquals("ok", upstream.answers(client, it)) }
                    // The latest answer can still be on a client thread's stack, which keeps its token from the collector.
                    assertEquals("ok", upstream.answers(client, "synthetic-latest"))

                    assertEquals(emptyList<String>(), cooldowns.stillKept(renewed), "tokens with nothing left to say")
                    assertEquals(HELD_MS, cooldowns.heldMs(REFUSED), "a refusal that stands is not forgotten")
                    assertEquals(0L, cooldowns.heldMs(SLOW), "a token on a send under way is not forgotten")

                    upstream.releaseSlow.countDown()
                    sending.await()
                    assertEquals("ok", upstream.answers(client, "synthetic-after-the-refusal"))
                    System.gc()
                    assertEquals(HELD_MS, cooldowns.heldMs(SLOW), "what the send learned is what its token reads")

                    now.addAndGet(HELD_MS)
                    assertEquals("ok", upstream.answers(client, "synthetic-after-the-holds"))
                    assertEquals(emptyList<String>(), cooldowns.stillKept(listOf(REFUSED, SLOW)), "holds that ran out")
                }
            }
        }
    }

    private fun UpstreamCooldowns.heldMs(token: String): Long? = observed(key(token))?.remainingMs()

    /** Which of [tokens] are still remembered once the collector has had its chance at them. */
    private fun UpstreamCooldowns.stillKept(tokens: List<String>): List<String> {
        repeat(COLLECTIONS) { if (tokens.any { observed(key(it)) != null }) System.gc() }
        return tokens.filter { observed(key(it)) != null }
    }

    private fun key(token: String): String = checkNotNull(CredentialKey.fromHeaders(mapOf(CARRIER to token)))
}

/** Answers every token but two, which it refuses with a limit: [REFUSED] at once, [SLOW] once it is released. */
private class LimitingUpstream : AutoCloseable {
    val slowArrived = CompletableDeferred<Unit>()
    val releaseSlow = CountDownLatch(1)
    private val workers = Executors.newCachedThreadPool()
    private val server = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)

    init {
        server.executor = workers
        server.createContext("/") { exchange ->
            exchange.requestBody.use { it.readBytes() }
            val token = exchange.requestHeaders.getFirst(CARRIER)
            if (token == SLOW) {
                slowArrived.complete(Unit)
                releaseSlow.await()
            }
            val limited = token == REFUSED || token == SLOW
            val answer = (if (limited) LIMIT else "ok").toByteArray()
            if (limited) exchange.responseHeaders.add("Retry-After", "60")
            exchange.sendResponseHeaders(if (limited) 429 else 200, answer.size.toLong())
            exchange.responseBody.use { it.write(answer) }
        }
        server.start()
    }

    suspend fun answers(client: UpstreamClient, token: String): String =
        client.posted(context(token), "{}") { it.bodyTextLimited(100) }

    suspend fun refuses(client: UpstreamClient, token: String) {
        val _ = assertEnds<UpstreamFailed> { client.posted(context(token), "{}") { error("the provider refused it") } }
    }

    private fun context(token: String) = PostContext(
        url = "http://127.0.0.1:${server.address.port}/",
        auth = CallerToken(token),
        extraHeaders = { emptyMap() },
        replies = Replies(OpenAiReplies),
    )

    override fun close() {
        releaseSlow.countDown()
        server.stop(0)
        workers.shutdown()
    }
}

private class CallerToken(private val token: String) : RefreshableAuthProvider {
    override suspend fun credentials(): Credentials = Credentials.ApiKey(token, CARRIER, "")
    override suspend fun refresh(): Credentials? = null
    override suspend fun describe(): AuthDescription = AuthDescription(true, "caller", emptyMap())
}
