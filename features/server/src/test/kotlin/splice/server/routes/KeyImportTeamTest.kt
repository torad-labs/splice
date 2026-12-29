// A key imported with a team (docs/specs/server-mode.md, F1): the team is set and the key kept together, or neither
// is. A worker that has retired answers 503 and keeps nothing, so the same import on its successor does both; an
// import refused as a duplicate leaves the person's team as it was.
package splice.server.routes

import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertInstanceOf
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import splice.server.ServerRig
import splice.server.profile.ServerMode
import java.net.URI
import java.net.http.HttpClient
import java.net.http.HttpRequest
import java.net.http.HttpResponse
import java.nio.file.Path
import java.security.MessageDigest
import java.util.HexFormat

internal class KeyImportTeamTest {
    @TempDir lateinit var state: Path

    private val http = HttpClient.newHttpClient()
    private val rig = ServerRig()
    private val config = rig.config.copy(admins = listOf(ADMIN))
    private val key = "${PREFIX}_${"a".repeat(40)}"
    private val digest = HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(key.toByteArray()))

    @AfterEach
    fun stop() {
        rig.close()
    }

    /** The import of Ada's key, putting her on [team]. */
    private fun import(team: String): String =
        """{"person":"$ADA","prefix":"$PREFIX","hash":"$digest","team":"$team"}"""

    private fun send(method: String, path: String, admin: String, body: String? = null): HttpResponse<String> {
        val publisher = body?.let(HttpRequest.BodyPublishers::ofString) ?: HttpRequest.BodyPublishers.noBody()
        val request = HttpRequest.newBuilder(URI.create("http://127.0.0.1:${rig.port}$path"))
            .header("x-api-key", admin)
            .header("Content-Type", "application/json")
            .method(method, publisher)
        return http.send(request.build(), HttpResponse.BodyHandlers.ofString())
    }

    /** How many keys Ada holds, as an admin lists them over the listener. */
    private fun keysOfAda(admin: String): Int {
        val listed = send("GET", "/server/api/keys?person=$ADA", admin)
        assertEquals(200, listed.statusCode(), listed.body())
        return Json.parseToJsonElement(listed.body()).jsonObject.getValue("keys").jsonArray.size
    }

    /** The team Ada is on by her own settings, as the answer to a change of another setting of hers says it. */
    private fun teamOfAda(mode: ServerMode): String? {
        val other = Json.parseToJsonElement("""{"rpm":0}""").jsonObject
        val answer = runBlocking { mode.personApi.set(ADA, other) }
        val settings = assertInstanceOf(ServerAnswer.Done::class.java, answer).body
        return settings.getValue("team").jsonPrimitive.contentOrNull
    }

    // A retired worker's listener takes no request, so its part is asked the way the daemon's control plane asks it.
    @Test
    fun `a retired worker answers 503 and keeps nothing, and the same import on its successor does both`() {
        val retired = rig.open(state, emptyList(), config)
        runBlocking { retired.retire() }
        val asked = Json.parseToJsonElement(import("core")).jsonObject

        val answer = runBlocking { retired.keyApi.importKey(asked) }
        assertEquals(503, assertInstanceOf(ServerAnswer.Refused::class.java, answer).status.value)

        val successor = rig.open(state, emptyList(), config)
        val admin = rig.keyFor(ADMIN)
        assertEquals(0, keysOfAda(admin), "the retired worker kept the key")
        assertNull(teamOfAda(successor), "the retired worker set the team")

        val again = send("POST", "/server/api/keys/import", admin, import("core"))
        assertEquals(201, again.statusCode(), again.body())
        assertEquals(1, keysOfAda(admin))
        assertEquals("core", teamOfAda(successor))
    }

    @Test
    fun `an import refused as a duplicate leaves the person's team as it was`() {
        val mode = rig.open(state, emptyList(), config)
        val admin = rig.keyFor(ADMIN)
        assertEquals(201, send("POST", "/server/api/keys/import", admin, import("core")).statusCode())

        val duplicate = send("POST", "/server/api/keys/import", admin, import("ops"))

        assertEquals(409, duplicate.statusCode(), duplicate.body())
        assertTrue("already exists" in duplicate.body(), duplicate.body())
        assertEquals("core", teamOfAda(mode))
        assertEquals(1, keysOfAda(admin))
    }
}

private const val ADMIN = "admin@team.example"
private const val ADA = "ada@team.example"
private const val PREFIX = "spk_fixture0"
