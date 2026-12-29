// One turn, two logins, one ledger: every login spends its own token exchanges. The turn's first login is refused and
// its token endpoint never answers; the login it moves to holds an expired token whose first renewal cannot answer
// either, and whose second one lands. Over a real server, which answers only the renewed token.
package splice.upstream.transport

import com.sun.net.httpserver.HttpServer
import kotlinx.coroutines.runBlocking
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import splice.core.auth.AuthDescription
import splice.core.auth.Credentials
import splice.core.auth.LoginAnswer
import splice.core.auth.RefreshOutcome
import splice.core.auth.RefreshableAuthProvider
import splice.core.failure.FailureCause
import splice.upstream.TurnRetry
import splice.upstream.TurnWaits
import splice.upstream.failure.Replies
import splice.upstream.retry.RetryLedger
import java.net.InetSocketAddress
import splice.upstream.testing.OpenAiTestReplies as OpenAiReplies

private const val TOTAL_MS = 60_000L
private const val REPLY_LIMIT_BYTES = 100
private val BUSY = RefreshOutcome.Unavailable("token endpoint busy")

class UpstreamLoginRenewalBudgetTest {

    @Test
    fun `a login whose expired token is renewed late still has its own exchanges after another login spent its own`() {
        val waits = mutableListOf<Long>()
        val turn = TurnRetry(RetryLedger(), TurnWaits { afterMs, _, _ -> waits += afterMs })
        val server = server()
        val client = UpstreamTransport().defaultClient(TOTAL_MS)
        val upstream = UpstreamClient(TOTAL_MS, client = client)
        fun post(auth: RefreshableAuthProvider): String = runBlocking {
            val context = PostContext(
                url = "http://127.0.0.1:${server.address.port}/v1/messages",
                auth = auth,
                extraHeaders = { emptyMap() },
                replies = Replies(OpenAiReplies),
                recovery = PostRecovery(clientFrameEmitted = { false }),
                limits = PostLimits(retry = turn),
            )
            upstream.posted(context, "{}") { it.bodyTextLimited(REPLY_LIMIT_BYTES) }
        }
        try {
            val refused = assertEnds<UpstreamFailed> { val _ = post(RefusedLogin()) }
            assertTrue(refused.cause is FailureCause.Provider.AuthRejected, "${refused.cause}")
            assertEquals(listOf(2_000L, 4_000L), waits, "the first login spent its three exchanges")

            assertEquals("done", post(ExpiredLogin()))
            assertEquals(listOf(2_000L, 4_000L, 2_000L), waits, "the second login's own second exchange")
        } finally {
            client.close()
            server.stop(0)
        }
    }

    private fun server(): HttpServer {
        val server = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
        server.createContext("/") { exchange ->
            exchange.requestBody.use { it.readBytes() }
            val served = exchange.requestHeaders.getFirst("Authorization") == "Bearer renewed"
            val answer = if (served) "done" else """{"error":{"message":"token expired"}}"""
            exchange.sendResponseHeaders(if (served) 200 else 401, answer.length.toLong())
            exchange.responseBody.use { it.write(answer.toByteArray()) }
        }
        server.start()
        return server
    }

    /** A login the provider refuses, whose token endpoint never answers. */
    private class RefusedLogin : RefreshableAuthProvider {
        override suspend fun credentials(): Credentials = Credentials.Bearer("refused")
        override suspend fun refresh(): Credentials? = null
        override suspend fun exchange(): RefreshOutcome = BUSY
        override suspend fun describe(): AuthDescription = AuthDescription(true, "refused", emptyMap())
    }

    /** A login whose token expired: the lookup's own renewal cannot answer, and the exchange the turn asks for lands. */
    private class ExpiredLogin : RefreshableAuthProvider {
        private var token: String? = null

        override suspend fun answer(): LoginAnswer = credentials()?.let(LoginAnswer::Granted)
            ?: LoginAnswer.Unrenewed(BUSY)
        override suspend fun credentials(): Credentials? = token?.let { Credentials.Bearer(it) }
        override suspend fun refresh(): Credentials {
            token = "renewed"
            return Credentials.Bearer("renewed")
        }
        override suspend fun describe(): AuthDescription = AuthDescription(true, "expired", emptyMap())
    }
}
