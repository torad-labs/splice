// What the tests of a provider served with no head share: one state folder and control port, the door and the control
// routes reached as Claude Code and the console reach them, and the waits on a live turn and on a sign-in.
package splice.app.desktop

import io.ktor.client.HttpClient
import io.ktor.client.engine.cio.CIO
import io.ktor.client.request.HttpRequestBuilder
import io.ktor.client.request.delete
import io.ktor.client.request.get
import io.ktor.client.request.header
import io.ktor.client.request.patch
import io.ktor.client.request.post
import io.ktor.client.request.put
import io.ktor.client.request.setBody
import io.ktor.client.statement.HttpResponse
import io.ktor.client.statement.bodyAsText
import kotlinx.coroutines.delay
import kotlinx.coroutines.withTimeout
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.io.TempDir
import splice.core.testing.TestPorts
import splice.storage.config.FileHeldKey
import splice.storage.config.MgmtKey
import splice.storage.config.StatePaths
import java.nio.file.Path
import java.util.concurrent.CopyOnWriteArrayList
import kotlin.time.Duration.Companion.milliseconds

private const val WAIT_MS = 20_000L
private val POLL = 50.milliseconds
private val SIGN_IN_ENDS = setOf("signed_in", "live_after_restart", "restarting", "failed")

/** [session] is the Claude Code session a door turn runs in where a test names no other. */
internal abstract class ProviderDaemonSupport(private val session: String) {
    protected val client = HttpClient(CIO)
    protected val json = Json { ignoreUnknownKeys = true }
    protected val logged = CopyOnWriteArrayList<String>()
    protected val controlPort: Int = TestPorts.reserve()

    @TempDir
    lateinit var tmp: Path

    protected val statePaths: StatePaths by lazy { StatePaths(baseOverride = tmp.resolve("state")) }
    private val terminal by lazy { FileHeldKey(statePaths.terminalKeyFile, "splice-terminal-", "claude", "", {}).get() }

    /** One turn naming [selector] through the gateway's door: its status and its whole answer. */
    protected suspend fun door(
        selector: String,
        stream: Boolean = false,
        session: String = this.session,
    ): Pair<Int, String> = answered(
        client.post("http://127.0.0.1:$controlPort/door/v1/messages") {
            header("Authorization", "Bearer $terminal")
            header("Content-Type", "application/json")
            header("x-claude-code-session-id", session)
            val messages = """[{"role":"user","content":"hello"}]"""
            setBody("""{"model":"$selector","stream":$stream,"max_tokens":64,"messages":$messages}""")
        },
    )

    protected suspend fun get(path: String): Pair<Int, String> = answered(client.get(control(path)) { bearer() })

    protected suspend fun delete(path: String): Pair<Int, String> = answered(client.delete(control(path)) { bearer() })

    protected suspend fun post(path: String, body: String): Pair<Int, String> =
        answered(client.post(control(path)) { sent(body) })

    protected suspend fun put(path: String, body: String): Pair<Int, String> =
        answered(client.put(control(path)) { sent(body) })

    protected suspend fun patch(path: String, body: String): Pair<Int, String> =
        answered(client.patch(control(path)) { sent(body) })

    private fun control(path: String) = "http://127.0.0.1:$controlPort$path"

    private fun HttpRequestBuilder.sent(body: String) {
        bearer()
        header("Content-Type", "application/json")
        setBody(body)
    }

    /** The management key, read from its file for each request, as the console and the CLI read it. */
    private fun HttpRequestBuilder.bearer() {
        header("Authorization", "Bearer ${MgmtKey(statePaths).get()}")
    }

    private suspend fun answered(response: HttpResponse): Pair<Int, String> =
        response.status.value to response.bodyAsText()

    protected suspend fun awaitLive(key: String, done: (List<JsonObject>) -> Boolean): List<JsonObject> =
        withTimeout(WAIT_MS) {
            var turns = live(key)
            while (!done(turns)) {
                delay(POLL)
                turns = live(key)
            }
            turns
        }

    private suspend fun live(key: String): List<JsonObject> {
        val (status, body) = get("/api/heads/$key/turns/live")
        assertEquals(200, status, "a provider's live turns read by its key: $body")
        return json.parseToJsonElement(body).jsonObject.getValue("turns").jsonArray.map { it.jsonObject }
    }

    /** The state sign-in [id] on [key] ends in. */
    protected suspend fun awaitLogin(key: String, id: String): String = withTimeout(WAIT_MS) {
        var state = ""
        while (state !in SIGN_IN_ENDS) {
            delay(POLL)
            val (status, body) = get("/api/auth/$key/login/$id")
            assertEquals(200, status, body)
            state = json.parseToJsonElement(body).jsonObject.str("state")
        }
        state
    }

    protected fun orderBody(labels: List<String>): String =
        labels.joinToString(",", "{\"order\":[", "]}") { "\"$it\"" }

    protected fun JsonObject.labels(key: String): List<String> =
        getValue(key).jsonArray.map { it.jsonPrimitive.content }

    protected fun JsonObject.str(key: String): String = getValue(key).jsonPrimitive.content
}
