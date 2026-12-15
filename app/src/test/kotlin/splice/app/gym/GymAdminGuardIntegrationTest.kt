package splice.app.gym

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.put
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.net.http.HttpRequest
import java.net.http.HttpResponse
import java.nio.file.Path

private const val VERIFY = "/api/gym/requests/v1/native-key/verify"

class GymAdminGuardIntegrationTest {
    @Test
    fun `only management may verify an ordinary key and only public binding fields come back`(@TempDir home: Path) =
        GymServer(home).run {
            val body = form(key)
            for (token in listOf(console, key, adminKey)) {
                post(body, token = token, status = 401)
            }
            val expected = buildJsonObject {
                put("eligible", true)
                put("key_id", key.substringBeforeLast('_'))
                put("person", PERSON)
                put("command", "box")
            }
            assertEquals(expected, post(body))
            assertEquals(expected, post(body.padEnd(16_384)))
            assertEquals(refused("admin_key_forbidden"), verify(adminKey))
            assertEquals(refused("admin_key_forbidden"), verify(mint(PLAIN_ADMIN)))
            assertEquals(refused("non_ordinary_key"), verify(serviceKey()))
            assertEquals(refused("invalid_or_inactive_key"), verify("unknown-credential"))
            assertEquals(refused("command_unavailable"), verify(key, "not-served"))
            assertTrue(wires.isEmpty())
        }

    @Test
    fun `preflight rejects unbounded malformed ambiguous and open ended input`(@TempDir home: Path) =
        GymServer(home).run {
            val body = form(key)
            val invalid = listOf(
                body.padEnd(16_385),
                body.dropLast(1),
                """{"key":"$key"}""",
                """{"command":"box"}""",
                """{"key":"$key","command":"box","other":"x"}""",
                """{"key":"wrong","key":"$key","command":"box"}""",
                """{"key":"$key","command":"wrong","command":"box"}""",
                """{"key":1234,"command":"box"}""",
                """{"key":"$key","command":false}""",
                """{"key":"$key","command":null}""",
                form("   "),
                form(key, ""),
                form("a".repeat(257)),
                form(key, "x".repeat(257)),
                form("bad\u007fkey"),
                form(key, "b\nox"),
            )
            val error = buildJsonObject { put("error", "invalid_request") }
            invalid.forEach { assertEquals(error, post(it, status = 400)) }
            val bytes = form("X").encodeToByteArray()
            bytes[bytes.indexOf('X'.code.toByte())] = 0xff.toByte()
            assertEquals(error, sendVerification(bytes, mgmt, 400, key))
            assertEquals(refused("invalid_or_inactive_key"), verify("a".repeat(256)))
            assertEquals(refused("command_unavailable"), verify(key, "x".repeat(256)))
        }

    @Test
    fun `a real admin binding is unsupported even with the right command and owner`(@TempDir home: Path) =
        GymServer(home).run {
            val episode = GymClient(this)
            val form = episode.form.replace(key.substringBeforeLast('_'), adminKey.substringBeforeLast('_'))
                .replace(PERSON, ADMIN)
            val grant = enroll(form)
            assertEquals("false", grant.text("supported"))
            assertEquals("principal_or_command_unavailable", grant.text("reason"))
            assertEquals("unsupported", episode.close().single().text("coverage"))
        }

    @Test
    fun `promotion on live restart stops observation for an already enrolled principal`(@TempDir home: Path) =
        GymServer(home).run {
            val episode = GymClient(this)
            assertEquals("true", episode.enroll().text("supported"))
            send(request("/api/server/stop"), "{}")
            assertEquals(refused("server_unavailable"), verify(key))
            val config = """{"listen":"127.0.0.1:$listen","commands":["box"],"admins":["$ADMIN","$PERSON"],""" +
                """"start":true}"""
            val restart = send(request("/api/server/configure"), config)
            assertEquals("true", Json.parseToJsonElement(restart).jsonObject.text("started"))
            send(request("/server/api/keys", key, listen))
            assertEquals(refused("admin_key_forbidden"), verify(key))
            assertTrue("answer-sentinel" in send(episode.native(), CHAT_BODY))
            val terminal = episode.close().single()
            assertEquals("complete", terminal.text("coverage"))
            assertEquals("0", terminal.text("request_count"))
            assertEquals("0", terminal.text("upstream_count"))
            assertEquals("0", terminal.text("turn_count"))
        }

    private fun form(secret: String, command: String = "box"): String = buildJsonObject {
        put("key", secret)
        put("command", command)
    }.toString()

    private fun refused(reason: String): JsonObject = buildJsonObject {
        put("eligible", false)
        put("reason", reason)
    }

    private fun GymServer.verify(secret: String, command: String = "box"): JsonObject =
        sendVerification(form(secret, command).encodeToByteArray(), mgmt, 200, secret)

    private fun GymServer.post(body: String, token: String = mgmt, status: Int = 200): JsonObject =
        sendVerification(body.encodeToByteArray(), token, status, key)

    private fun GymServer.sendVerification(bytes: ByteArray, token: String, status: Int, secret: String): JsonObject {
        val request = request(VERIFY, token).POST(HttpRequest.BodyPublishers.ofByteArray(bytes)).build()
        val response = client.send(request, HttpResponse.BodyHandlers.ofString())
        assertEquals(status, response.statusCode())
        assertEquals("no-store", response.headers().firstValue("Cache-Control").orElse(null))
        assertFalse(secret in response.body())
        assertTrue(logs.none { secret in it })
        return Json.parseToJsonElement(response.body()).jsonObject
    }
}
