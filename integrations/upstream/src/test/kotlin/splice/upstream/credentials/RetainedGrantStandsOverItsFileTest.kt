// NEW: a granted pair whose write failed waits in memory, and the file it replaces could not be read at that moment
// either. When the folder opens again the pair is written only over the very file it was renewed from. Without that
// proof it used to be written over any file it found, so a sign-in made meanwhile was lost. Driven as turns are, with
// a 401 from an upstream's socket starting the renewal, and the socket saying which login each turn sent.
package splice.upstream.credentials

import com.sun.net.httpserver.HttpServer
import kotlinx.coroutines.runBlocking
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import splice.core.auth.AuthDescription
import splice.core.auth.Credentials
import splice.core.auth.LoginAnswer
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
import splice.upstream.transport.UpstreamTransport
import splice.upstream.transport.posted
import java.net.InetAddress
import java.net.InetSocketAddress
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.attribute.PosixFilePermissions
import java.util.concurrent.CopyOnWriteArrayList

private const val POST_MS = 60_000L
private const val REPLY_BYTES = 64
private const val OLD_PAIR = "access-old\nrefresh-old"
private const val RENEWED_PAIR = "access-renewed\nrefresh-renewed"
private const val PEER_PAIR = "access-peer\nrefresh-peer"

class RetainedGrantStandsOverItsFileTest {
    @TempDir
    lateinit var root: Path

    private val folder: Path by lazy { Files.createDirectory(root.resolve("login")) }
    private val file: Path by lazy { Files.writeString(folder.resolve("auth"), OLD_PAIR) }

    private fun mode(path: Path, permissions: String) {
        Files.setPosixFilePermissions(path, PosixFilePermissions.fromString(permissions))
    }

    /** A login whose file holds its access token and its refresh token, a line each. The token endpoint grants
     *  [RENEWED_PAIR], and the folder is closed by the time the grant arrives. */
    private inner class Login : RefreshableAuthProvider {
        private val renewal: TokenRenewal = TokenRenewal(
            file,
            "test",
            WallClock { 0L },
            LogSink { },
            null,
            RefreshExchange<String>(
                RefreshCall<String> {
                    mode(folder, "---------")
                    RefreshAttempt.Granted(RENEWED_PAIR)
                },
                { it.lines().first() },
            ) { pair() },
        )

        private fun pair(): RenewalPair<String> {
            val (access, refresh) = renewal.text.read().lines()
            return RenewalPair(
                access = access,
                refresh = refresh,
                adopt = { peer -> RefreshOutcome.Refreshed(Credentials.Bearer(peer)) },
                persist = { _, grant, granted ->
                    renewal.persist(grant)
                    RefreshOutcome.Refreshed(Credentials.Bearer(granted))
                },
            )
        }

        override suspend fun answer(): LoginAnswer {
            val held = HeldToken(Credentials.Bearer(renewal.text.read().lines().first()), null)
            return renewal.answer(held, RenewalWindows(proactiveMs = 0L, floorMs = 0L))
        }

        override suspend fun credentials(): Credentials? = (answer() as? LoginAnswer.Granted)?.credentials
        override suspend fun refresh(): Credentials? =
            (exchange(null) as? RefreshOutcome.Refreshed)?.credentials

        override suspend fun exchange(refused: Credentials?): RefreshOutcome = renewal.exchange(refused)
        override suspend fun describe(): AuthDescription = AuthDescription(true, "test")
    }

    /** An upstream that refuses only the old access token and keeps every token it was [sent]. */
    private class Upstream : AutoCloseable {
        private val server = HttpServer.create(InetSocketAddress(InetAddress.getLoopbackAddress(), 0), 0)
        private val client = UpstreamClient(POST_MS, client = UpstreamTransport().defaultClient(POST_MS))
        val sent = CopyOnWriteArrayList<String>()

        init {
            server.createContext("/") { exchange ->
                val token = exchange.requestHeaders.getFirst("Authorization").removePrefix("Bearer ")
                sent += token
                exchange.sendResponseHeaders(if (token == "access-old") 401 else 200, -1)
                exchange.close()
            }
            server.start()
        }

        fun turn(login: Login) {
            val context = PostContext(
                url = "http://127.0.0.1:${server.address.port}/v1",
                auth = login,
                extraHeaders = { emptyMap() },
                replies = Replies(OpenAiTestReplies),
                recovery = PostRecovery(clientFrameEmitted = { false }),
            )
            val _ = runBlocking { client.posted(context, "{}") { it.bodyTextLimited(REPLY_BYTES) } }
        }

        override fun close() {
            server.stop(0)
        }
    }

    /** The first turn, whose renewal is granted and cannot be written, then [later] on the same login. */
    private fun afterUnwrittenGrant(later: Upstream.(Login) -> Unit) = Upstream().use { upstream ->
        val login = Login()
        try {
            upstream.turn(login)
            assertEquals(listOf("access-old", "access-renewed"), upstream.sent.toList(), "served from memory")
            upstream.later(login)
        } finally {
            mode(folder, "rwx------")
        }
    }

    @Test
    fun `a sign-in made while the folder was closed is served and never replaced`() = afterUnwrittenGrant { login ->
        mode(folder, "rwx------")
        Files.writeString(file, PEER_PAIR)

        turn(login)

        assertEquals("access-peer", sent.last(), "the new sign-in is the login now")
        assertEquals(PEER_PAIR, Files.readString(file))
    }

    @Test
    fun `the file the pair was renewed from takes the pair once it can be written`() = afterUnwrittenGrant { login ->
        // The folder takes writes again, and the file cannot be read: it may be anyone's.
        mode(folder, "rwx------")
        mode(file, "---------")
        turn(login)
        assertEquals("access-renewed", sent.last())
        mode(file, "rw-------")
        assertEquals(OLD_PAIR, Files.readString(file), "a file nothing proves is not replaced")

        turn(login)

        assertEquals("access-renewed", sent.last())
        assertEquals(RENEWED_PAIR, Files.readString(file), "the waiting pair is on disk")
    }
}
