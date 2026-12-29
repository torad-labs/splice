// NEW: a refresh token is refused while a peer replaces the credential file, and the file read after the refusal no
// longer holds that refresh token. The refusal is then about a pair that has left: a peer's access token there serves
// the turn, and a document with no tokens leaves the refusal unconfirmed. Both used to be reported as a confirmed
// invalid_grant. Driven as a turn is, a 401 from an upstream's socket and the renewal it asks for.
package splice.upstream.credentials

import com.sun.net.httpserver.HttpServer
import kotlinx.coroutines.runBlocking
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import splice.core.auth.AuthDescription
import splice.core.auth.Credentials
import splice.core.auth.RefreshAttempt
import splice.core.auth.RefreshCall
import splice.core.auth.RefreshOutcome
import splice.core.auth.RefreshableAuthProvider
import splice.core.util.LogSink
import splice.core.util.WallClock
import splice.upstream.failure.Replies
import splice.upstream.testing.OpenAiTestReplies
import splice.upstream.transport.PostContext
import splice.upstream.transport.PostRecovery
import splice.upstream.transport.UpstreamClient
import splice.upstream.transport.UpstreamFailed
import splice.upstream.transport.UpstreamTransport
import splice.upstream.transport.assertEnds
import splice.upstream.transport.posted
import java.net.InetAddress
import java.net.InetSocketAddress
import java.nio.file.Files
import java.nio.file.Path
import java.util.concurrent.CopyOnWriteArrayList

private const val POST_MS = 60_000L
private const val REPLY_BYTES = 64
private const val OLD_ACCESS = "access-old"

class RefusalOverReplacedLoginTest {
    @TempDir
    lateinit var folder: Path

    /** A login whose file holds its access token, then its refresh token where it has one, a line each. The token
     *  endpoint refuses, and by then a peer has replaced the file with [peer]. */
    private class Login(private val file: Path, private val peer: String) : RefreshableAuthProvider {
        val renewals = CopyOnWriteArrayList<RefreshOutcome>()

        private val renewal = TokenRenewal(
            file,
            "test",
            WallClock { 0L },
            LogSink { },
            null,
            RefreshExchange<String>(
                RefreshCall<String> {
                    Files.writeString(file, peer)
                    RefreshAttempt.InvalidGrant()
                },
                { it },
            ) { pair() },
        )

        private fun lines(): List<String> = Files.readAllLines(file)

        private fun pair(): RenewalPair<String>? {
            val tokens = lines().ifEmpty { return null }
            return RenewalPair(
                access = tokens[0],
                refresh = tokens.getOrNull(1),
                adopt = { access -> RefreshOutcome.Refreshed(Credentials.Bearer(access)) },
                persist = { _, _, _ -> error("nothing is granted") },
            )
        }

        override suspend fun credentials(): Credentials = Credentials.Bearer(lines().first())
        override suspend fun refresh(): Credentials? = (exchange(null) as? RefreshOutcome.Refreshed)?.credentials
        override suspend fun exchange(refused: Credentials?): RefreshOutcome =
            renewal.exchange(refused).also { renewals += it }

        override suspend fun describe(): AuthDescription = AuthDescription(true, "test")
    }

    /** Posts one turn on [login] to an upstream that refuses only [OLD_ACCESS], and returns the tokens it was sent. */
    private fun turn(login: Login, post: suspend (UpstreamClient, PostContext) -> Unit): List<String> {
        val sent = CopyOnWriteArrayList<String>()
        val server = HttpServer.create(InetSocketAddress(InetAddress.getLoopbackAddress(), 0), 0)
        server.createContext("/") { exchange ->
            val token = exchange.requestHeaders.getFirst("Authorization").removePrefix("Bearer ")
            sent += token
            exchange.sendResponseHeaders(if (token == OLD_ACCESS) 401 else 200, -1)
            exchange.close()
        }
        server.start()
        try {
            val context = PostContext(
                url = "http://127.0.0.1:${server.address.port}/v1",
                auth = login,
                extraHeaders = { emptyMap() },
                replies = Replies(OpenAiTestReplies),
                recovery = PostRecovery(clientFrameEmitted = { false }),
            )
            val client = UpstreamClient(POST_MS, client = UpstreamTransport().defaultClient(POST_MS))
            runBlocking { post(client, context) }
        } finally {
            server.stop(0)
        }
        return sent
    }

    @Test
    fun `a peer's access token with no refresh token beside it still serves the refused turn`() {
        val file = Files.writeString(folder.resolve("auth"), "$OLD_ACCESS\nrefresh-old")
        val login = Login(file, peer = "access-peer")

        val sent = turn(login) { client, context ->
            val _ = client.posted(context, "{}") { it.bodyTextLimited(REPLY_BYTES) }
        }

        assertEquals(listOf(OLD_ACCESS, "access-peer"), sent)
        assertEquals("access-peer", Files.readString(file), "the peer's file stands as it wrote it")
    }

    @Test
    fun `a file that no longer holds the refused pair leaves the refusal unconfirmed`() {
        val file = Files.writeString(folder.resolve("auth"), "$OLD_ACCESS\nrefresh-old")
        val login = Login(file, peer = "")

        val sent = turn(login) { client, context ->
            val _ = assertEnds<UpstreamFailed> {
                val _ = client.posted(context, "{}") { it.bodyTextLimited(REPLY_BYTES) }
            }
        }

        val unconfirmed = RefreshOutcome.Rejected(
            "invalid_grant; the credential file changed during the renewal",
            RefreshOutcome.Rejected.Kind.UNCONFIRMED,
        )
        assertEquals(listOf<RefreshOutcome>(unconfirmed), login.renewals.toList())
        assertEquals(listOf(OLD_ACCESS), sent, "nothing else is sent")
    }
}
