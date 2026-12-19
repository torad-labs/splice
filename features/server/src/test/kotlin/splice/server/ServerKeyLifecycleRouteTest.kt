package splice.server

import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.Timeout
import org.junit.jupiter.api.io.TempDir
import splice.server.profile.ServerMode
import splice.server.routes.ServerAnswer
import java.net.URI
import java.net.http.HttpClient
import java.net.http.HttpRequest
import java.net.http.HttpResponse
import java.nio.file.Path

internal class ServerKeyLifecycleRouteTest {
    @TempDir lateinit var folder: Path

    @Test
    @Timeout(15)
    fun `listener status and revocation events authenticate without recording key use`() {
        val rig = ServerRig()
        val config = rig.config.copy(admins = listOf(ADMIN), adminCidrs = listOf("127.0.0.1"))
        val mode = rig.open(folder, emptyList(), config)
        try {
            val owner = rig.keyFor("ci")
            val admin = rig.keyFor(ADMIN)
            HttpClient.newHttpClient().use { http ->
                assertEquals(401, request(http, rig.port, STATUS).statusCode())
                assertEquals(401, request(http, rig.port, "$EVENTS?token=$admin").statusCode())
                assertEquals(403, request(http, rig.port, STATUS, owner).statusCode())
                assertEquals(403, request(http, rig.port, EVENTS, owner).statusCode())
                val status = request(http, rig.port, STATUS, admin)
                assertEquals(200, status.statusCode(), status.body())
                assertEquals("no-store", status.headers().firstValue("Cache-Control").orElse(""))
                val fields = Json.parseToJsonElement(status.body()).jsonObject
                assertEquals(setOf("live", "active_generation", "revoked_at"), fields.keys)
                assertLive(fields, expected = true)
                followsRevoke(http, rig.port, admin, owner, mode)
                val after = request(http, rig.port, STATUS, admin).body()
                assertLive(Json.parseToJsonElement(after).jsonObject, expected = false)
            }
            val listed = (mode.keyApi.list(ADMIN) as ServerAnswer.Done).body.getValue("keys").jsonArray
            assertEquals(JsonNull, listed.single().jsonObject.getValue("last_used_at"))
        } finally {
            rig.close()
        }
    }

    @Test
    fun `status and feed reject an admin outside the allowed address range`() {
        val rig = ServerRig()
        val config = rig.config.copy(admins = listOf(ADMIN), adminCidrs = listOf("203.0.113.0/24"))
        rig.open(folder, emptyList(), config)
        try {
            val admin = rig.keyFor(ADMIN)
            HttpClient.newHttpClient().use { http ->
                assertEquals(403, request(http, rig.port, STATUS, admin).statusCode())
                assertEquals(403, request(http, rig.port, EVENTS, admin).statusCode())
            }
        } finally {
            rig.close()
        }
    }

    private fun assertLive(body: JsonObject, expected: Boolean) {
        assertEquals(expected.toString(), body.getValue("live").jsonPrimitive.content)
        assertEquals(expected, body.getValue("active_generation") != JsonNull)
        assertEquals(expected, body.getValue("revoked_at") == JsonNull)
    }

    private fun followsRevoke(http: HttpClient, port: Int, admin: String, owner: String, mode: ServerMode) {
        val events = http.send(httpRequest(port, EVENTS, admin), HttpResponse.BodyHandlers.ofLines())
        assertEquals(200, events.statusCode())
        events.body().use { lines ->
            val wire = lines.iterator()
            assertEquals("event: resync", wire.next())
            assertEquals("data: {}", wire.next())
            assertEquals("", wire.next())
            runBlocking { mode.keyApi.revokePerson("ci") }
            assertEquals("event: revoke", wire.next())
            val changed = wire.next()
            assertTrue("\"person\":\"ci\"" in changed)
            assertFalse(owner in changed)
            val fields = Json.parseToJsonElement(changed.removePrefix("data: ")).jsonObject
            assertEquals(setOf("person", "revoked_at"), fields.keys)
        }
    }

    private fun request(http: HttpClient, port: Int, path: String, key: String? = null): HttpResponse<String> =
        http.send(httpRequest(port, path, key), HttpResponse.BodyHandlers.ofString())

    private fun httpRequest(port: Int, path: String, key: String?): HttpRequest {
        val request = HttpRequest.newBuilder(URI.create("http://127.0.0.1:$port$path"))
            .header("X-Forwarded-For", "203.0.113.42")
        key?.let { request.header("Authorization", "Bearer $it") }
        return request.build()
    }
}

private const val ADMIN = "ops@team.example"
private const val STATUS = "/server/people/CI/status"
private const val EVENTS = "/server/keys/events"
