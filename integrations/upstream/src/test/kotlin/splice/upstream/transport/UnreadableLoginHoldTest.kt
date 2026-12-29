// What a refusal left on a head's login is kept in files, its own hold in one and its provider's word on its limits in
// another, which the head reads back after a restart. A file that is there and cannot be read must be said: the login
// then takes turns its provider may refuse again, and nothing else tells the operator why. The head serves either way.
package splice.upstream.transport

import com.sun.net.httpserver.HttpServer
import kotlinx.coroutines.runBlocking
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import splice.core.auth.CredentialKey
import splice.core.util.LogSink
import splice.upstream.failure.Replies
import splice.upstream.retry.FileProviderHoldStore
import java.net.InetSocketAddress
import java.nio.file.Files
import java.nio.file.Path
import splice.upstream.testing.OpenAiTestReplies as OpenAiReplies

private const val POST_MS = 10_000L

class UnreadableLoginHoldTest {
    @Test
    fun `a kept login hold the head cannot reach is said once, and a head with none kept says nothing`(
        @TempDir dir: Path,
    ) {
        assertEquals(emptyList<String>(), saidWhileServing(dir), "a first start has no file and nothing to say")

        // A link to itself: the name is there, and following it fails for every user, root included.
        Files.createSymbolicLink(dir.resolve("hold-login.json"), Path.of("hold-login.json"))
        val said = saidWhileServing(dir)

        assertEquals(1, said.size, "$said")
        assertTrue(said.single().startsWith("[login-hold] ignoring an unreadable hold"), said.single())
        assertFalse("hold-login" in said.single(), "the log never names the file: ${said.single()}")
    }

    @Test
    fun `a kept provider hold the head cannot reach is said when its credential sends`(@TempDir dir: Path) {
        val key = checkNotNull(CredentialKey.fromHeaders(mapOf("x-api-key" to "k")))
        val name = "hold-$key.json"
        Files.createSymbolicLink(dir.resolve(name), Path.of(name))

        val said = saidWhileServing(dir)

        // The head reads the file when it lists its credentials, and again if it forgot this idle one before the send.
        assertEquals(1, said.toSet().size, "$said")
        assertTrue(said.first().startsWith("[provider-hold] ignoring unreadable hold"), said.first())
        assertFalse(key in said.first(), "the log never names the credential: ${said.first()}")
    }

    /** What a head over the holds in [dir] logs while it starts and answers one turn. */
    private fun saidWhileServing(dir: Path): List<String> {
        val said = mutableListOf<String>()
        val server = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
        server.createContext("/") { exchange ->
            exchange.requestBody.use { it.readBytes() }
            exchange.sendResponseHeaders(200, 2)
            exchange.responseBody.use { it.write("ok".toByteArray()) }
        }
        server.start()
        try {
            UpstreamTransport().defaultClient(POST_MS).use { http ->
                val client = UpstreamClient(
                    totalTimeoutMs = POST_MS,
                    client = http,
                    holdStore = FileProviderHoldStore(dir.resolve("hold.json"), LogSink { said += it }),
                )
                val context = PostContext(
                    url = "http://127.0.0.1:${server.address.port}/",
                    auth = fakeAuth,
                    extraHeaders = { emptyMap() },
                    replies = Replies(OpenAiReplies),
                )
                assertEquals("ok", runBlocking { client.posted(context, "{}") { it.bodyTextLimited(100) } })
            }
        } finally {
            server.stop(0)
        }
        return said
    }
}
