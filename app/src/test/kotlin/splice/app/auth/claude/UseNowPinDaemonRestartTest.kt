// NEW: a Use now pin outlives a daemon restart, end to end (Nov 3, 2026). #461 saved the pins and put them back when the
// daemon built the head, and its tests built the pool the same way, but the install of #461 still dropped the pin
// on account-3: the head's start resets its pool (HeadLifecycle), and that reset cleared the pins it had just restored.
// No test started a head. This one runs the daemon's own path twice over one state folder: the head assembled by
// ManagedHeadFactory, then started, behind the real control plane, with the pin set and read where the console does.
package splice.app.auth.claude

import io.ktor.client.HttpClient
import io.ktor.client.engine.java.Java
import io.ktor.client.request.bearerAuth
import io.ktor.client.request.get
import io.ktor.client.request.post
import io.ktor.client.request.setBody
import io.ktor.client.statement.bodyAsText
import io.ktor.http.ContentType
import io.ktor.http.HttpStatusCode
import io.ktor.http.contentType
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.nio.file.Path

class UseNowPinDaemonRestartTest {
    @TempDir
    lateinit var home: Path

    /** The command's own sign-in and one added account, as an operator who pressed Use now on the second has them. */
    private fun fixture(): ClaudeNativePoolFixture = ClaudeNativePoolFixture(home).also { fixture ->
        fixture.seed("native")
        fixture.addLogin()
    }

    /** /api/auth's account_pool for the head, as the Accounts page reads it. */
    private suspend fun accountPool(client: HttpClient, rig: ClaudeNativePoolFixture.Rig): JsonObject {
        val response = client.get("http://127.0.0.1:${rig.server.listeningPort}/api/auth") { bearerAuth(rig.key.get()) }
        assertEquals(HttpStatusCode.OK, response.status, response.bodyAsText())
        return Json.parseToJsonElement(response.bodyAsText()).jsonObject.getValue(NATIVE_HEAD).jsonObject
            .getValue("account_pool").jsonObject
    }

    private fun JsonObject.text(key: String): String? = (get(key) as? JsonPrimitive)?.takeIf { it.isString }?.content

    @Test
    fun `a Use now pin is still set after the daemon restarts and starts the head again`() = runBlocking {
        val fixture = fixture()
        HttpClient(Java).use { client ->
            val before = fixture.rig()
            val other = try {
                val pool = accountPool(client, before)
                val pick = requireNotNull(pool.text("next_target_label"))
                // A login free to serve that the pool would not pick by itself: only a pin sends a turn there.
                val serving = pool.getValue("accounts").jsonArray.map { it.jsonObject }
                    .filter { (it["available"] as? JsonPrimitive)?.content == "true" }
                    .mapNotNull { it.text("label") }
                val other = serving.first { it != pick }
                val switch = "http://127.0.0.1:${before.server.listeningPort}/api/auth/$NATIVE_HEAD/switch"
                val pressed = client.post(switch) {
                    bearerAuth(before.key.get())
                    contentType(ContentType.Application.Json)
                    setBody("""{"label":"$other"}""")
                }
                assertEquals(HttpStatusCode.OK, pressed.status, pressed.bodyAsText())
                val pinned = accountPool(client, before)
                assertEquals(other, pinned.text("pinned_label"), "Use now takes")
                val moved = "the pin moves the command off the login it would have used"
                assertEquals(other, pinned.text("next_target_label"), moved)
                other
            } finally {
                before.close()
            }

            val after = fixture.rig()
            try {
                val pool = accountPool(client, after)
                assertEquals(other, pool.text("pinned_label"), "the pin outlives the restart")
                assertEquals(other, pool.text("next_target_label"), "the next turn takes the pinned login")
            } finally {
                after.close()
            }
        }
    }
}
