// What Anthropic's token endpoint answers decides whether a login's file is rewritten, kept, or blocked until the person
// signs in again. Driven over HTTP from a stand-in endpoint to the credential file; every token is synthetic.
package splice.auth.claude

import com.sun.net.httpserver.HttpServer
import kotlinx.coroutines.runBlocking
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import splice.core.auth.Credentials
import splice.core.util.EnvReader
import splice.core.util.WallClock
import java.net.InetSocketAddress
import java.nio.file.Files
import java.nio.file.Path

private const val AT_MS = 1_800_000_000_000L
private const val HTTP_OK = 200
private const val HTTP_BAD_REQUEST = 400

private val GRANTED = HTTP_OK to """{"access_token":"new","refresh_token":"next","expires_in":60}"""

class ClaudeTokenAnswerTest {
    @TempDir
    lateinit var folder: Path

    /** The endpoint's next status and body. */
    @Volatile
    private var answer: Pair<Int, String> = HTTP_OK to "{}"

    private val endpoint = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0).apply {
        createContext("/") { exchange ->
            exchange.use {
                val _ = it.requestBody.readBytes()
                val (status, body) = answer
                val bytes = body.toByteArray()
                it.sendResponseHeaders(status, bytes.size.toLong())
                it.responseBody.write(bytes)
            }
        }
        start()
    }

    private val credentials: Path get() = folder.resolve(".credentials.json")

    private val login by lazy {
        val clock = WallClock { AT_MS }
        val url = "http://127.0.0.1:${endpoint.address.port}/token"
        val env = EnvReader { name -> if (name == "CLAUDE_OAUTH_TOKEN_URL") url else null }
        val refresh = ClaudeOAuthRefresh({}, clock, env = env)
        ClaudeFolderAuth(folder, clock, ClaudeTokenRefresh(refresh::rotate))
    }

    private fun signedIn() = Files.writeString(
        credentials,
        """{"claudeAiOauth":{"accessToken":"old","refreshToken":"old-refresh","expiresAt":${AT_MS - 1}}}""",
    )

    @AfterEach
    fun stop() = endpoint.stop(0)

    @Test
    fun `an answer that carries no usable pair leaves the login's file as it was`() = runBlocking {
        signedIn()
        val before = Files.readString(credentials)
        val answers = listOf(
            """{"access_token":true,"refresh_token":"next","expires_in":60}""",
            """{"access_token":"new","refresh_token":7,"expires_in":60}""",
            """{"access_token":"new","refresh_token":" ","expires_in":60}""",
            """{"access_token":"new","refresh_token":"next","expires_in":0}""",
            """{"access_token":"new","refresh_token":"next","expires_in":-60}""",
            """{"access_token":"new","refresh_token":"next","expires_in":${Long.MAX_VALUE}}""",
        )

        for (body in answers) {
            answer = HTTP_OK to body
            assertNull(login.refresh(), body)
            assertEquals(before, Files.readString(credentials), body)
        }

        answer = GRANTED
        assertEquals(Credentials.Bearer("new"), login.refresh())
    }

    @Test
    fun `a refusal that only mentions invalid_grant is asked again`() = runBlocking {
        signedIn()

        answer = HTTP_BAD_REQUEST to """{"error":"invalid_request","error_description":"not invalid_grant"}"""
        assertNull(login.refresh())

        answer = GRANTED
        assertEquals(Credentials.Bearer("new"), login.refresh())
    }

    @Test
    fun `a dead refresh token is not sent again`() = runBlocking {
        signedIn()

        answer = HTTP_BAD_REQUEST to """{"error":"invalid_grant"}"""
        assertNull(login.refresh())

        answer = GRANTED
        assertNull(login.refresh())
    }
}
