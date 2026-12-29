// `GET /api/auth` answers with the fields the console and the checkup read and nothing a person could not share:
// a sign-in's file path, a key file's path and a read failure that quotes one stay out, and an API key shows only
// its masked form. The route is driven over HTTP with an OAuth login that describes itself as the real ones do and
// a real API-key provider holding a key.
package splice.app.control

import io.ktor.client.HttpClient
import io.ktor.client.engine.cio.CIO
import io.ktor.client.request.get
import io.ktor.client.request.header
import io.ktor.client.statement.bodyAsText
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.junit.jupiter.api.AfterAll
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.BeforeAll
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.TestInstance
import org.junit.jupiter.api.io.TempDir
import splice.core.auth.AuthDescription
import splice.core.auth.AuthProvider
import splice.core.util.EnvReader
import splice.storage.config.ConfigService
import splice.storage.config.KeyStore
import splice.storage.config.MgmtKey
import splice.storage.config.StatePaths
import splice.upstream.credentials.ApiKeyAuthProvider
import java.nio.file.Path

private const val OAUTH = "oauth"
private const val KEYED = "keyed"
private const val SECRET = "sk-test-0123456789abcdef"

@TestInstance(TestInstance.Lifecycle.PER_CLASS)
class AuthRouteFieldsTest {

    private val client = HttpClient(CIO)
    private lateinit var control: ControlServer
    private lateinit var key: String

    @BeforeAll
    fun setUp(@TempDir tmp: Path) {
        val paths = StatePaths(baseOverride = tmp.resolve("state"))
        val mgmt = MgmtKey(paths)
        key = mgmt.get()
        val oauth = object : AuthProvider {
            override suspend fun credentials() = null
            override suspend fun describe() = AuthDescription(
                present = true,
                kind = "chatgpt-oauth",
                fields = mapOf(
                    "auth_path" to "/home/someone/.config/splice/auth/codex.json",
                    "account_ref" to "1a2b3c4d",
                    "last_refresh" to "2026-10-12T10:00:00Z",
                    "read_error" to "NoSuchFileException: /home/someone/.codex/auth.json",
                ),
            )
        }
        val keyed = ApiKeyAuthProvider(
            envVar = "TEST_PROVIDER_API_KEY",
            keyFile = tmp.resolve("key-file"),
            envReader = EnvReader { if (it == "TEST_PROVIDER_API_KEY") SECRET else null },
            keyStore = KeyStore(tmp.resolve("keys.toml")),
        )
        control = controlServerFor(
            port = 0,
            heads = mapOf(
                OAUTH to managedStandIn(StandInHead(OAUTH), oauth),
                KEYED to managedStandIn(StandInHead(KEYED), keyed),
            ),
            config = ConfigService(paths),
            auth = ControlAuth(mgmtKey = mgmt, log = { }),
        )
        runBlocking { control.start() }
    }

    @AfterAll
    fun tearDown() {
        control.stop()
        client.close()
    }

    private fun answer(): String = runBlocking {
        client.get("http://127.0.0.1:${control.listeningPort}/api/auth") {
            header("Authorization", "Bearer $key")
        }.bodyAsText()
    }

    private fun loginOf(head: String, answer: String): JsonObject =
        Json.parseToJsonElement(answer).jsonObject.getValue(head).jsonObject

    @Test
    fun `an oauth login answers with its state, never its path, and a read failure as words`() {
        val login = loginOf(OAUTH, answer())
        assertEquals(setOf("present", "verdict", "read_error"), login.keys)
        val reason = login.getValue("read_error").jsonPrimitive.content
        assertEquals("can't read the login file", reason, "the reason stays, without the provider's text or path")
    }

    @Test
    fun `an api-key login answers with its variable and masked key, never the key or its file`() {
        val body = answer()
        assertEquals(setOf("present", "verdict", "env_var", "api_key_masked"), loginOf(KEYED, body).keys)
        assertFalse(body.contains(SECRET), "the key itself is never in the answer")
        assertFalse(body.contains("key-file"), "the key file's path is never in the answer")
    }
}
