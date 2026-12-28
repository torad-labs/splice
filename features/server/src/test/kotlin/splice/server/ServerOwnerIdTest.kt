package splice.server

import io.ktor.http.Parameters
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertInstanceOf
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import splice.core.server.ServedTokens
import splice.core.topology.ServerForwardAuth
import splice.core.topology.ServerTeams
import splice.server.routes.ServerAnswer
import java.net.URI
import java.net.http.HttpClient
import java.net.http.HttpRequest
import java.net.http.HttpResponse
import java.nio.file.Path
import java.security.MessageDigest
import java.util.HexFormat

internal class ServerOwnerIdTest {
    @TempDir lateinit var state: Path

    private val clock = SetClock()
    private val door = DoorStandIn().apply { billed = ServedTokens(prompt = 120, cached = 0, completion = 4) to 1.0 }
    private val rig = ServerRig(clock = clock, gateway = door).also { door.board = it.board }
    private val http = HttpClient.newHttpClient()

    @AfterEach
    fun stop() {
        rig.close()
    }

    // GOOD TEST: it caught a real mistake (Nov 28 to Dec 28, 2026).
    @Test
    fun `a plain imported owner uses their own budget and keeps usage through offboarding and restart`() {
        val config = rig.config.copy(
            admins = listOf(ADMIN),
            teams = ServerTeams(byDomain = mapOf("docs-bot" to "reserved")),
        )
        val mode = rig.open(state, emptyList(), config)
        val admin = rig.keyFor(ADMIN)
        assertImported(admin, "Docs-Bot", "docs-bot")
        assertEquals(403, send("/server/api/keys", IMPORTED_KEY).statusCode())
        val listed = json(send("/server/api/keys?person=DOCS-BOT", admin))
        val listedKey = listed.getValue("keys").jsonArray.single().jsonObject
        assertEquals("docs-bot", listedKey.getValue("person").jsonPrimitive.content)
        val budget = buildJsonObject {
            put("scope", "person")
            put("name", "DOCS-BOT")
            put("daily_usd", 1.0)
        }
        assertInstanceOf(ServerAnswer.Done::class.java, runBlocking { mode.books.budgetApi.set(budget) })
        assertEquals(200, turn().statusCode())
        clock.pass(1)
        val refused = turn()
        assertEquals(400, refused.statusCode())
        assertTrue("daily budget of docs-bot is spent" in refused.body())

        rig.close()
        val reopened = rig.open(state, emptyList(), config)
        assertEquals(200, send("/", IMPORTED_KEY).statusCode())
        val revoked = runBlocking { reopened.keyApi.revokePerson("DOCS-BOT") }
        val revocation = assertInstanceOf(ServerAnswer.Done::class.java, revoked)
        assertEquals("1", revocation.body.getValue("revoked").jsonPrimitive.content)
        rig.close()
        val afterOffboarding = rig.open(state, emptyList(), config)
        assertEquals(401, send("/", IMPORTED_KEY).statusCode())
        val asked = Parameters.build { append("person", "DOCS-BOT") }
        val usage = runBlocking { afterOffboarding.books.usageApi.rows(asked) }
        val rows = assertInstanceOf(ServerAnswer.Done::class.java, usage).body.getValue("rows").jsonArray
        val row = rows.single().jsonObject
        assertEquals("docs-bot", row.getValue("person").jsonPrimitive.content)
        assertEquals("120", row.getValue("prompt_tokens").jsonPrimitive.content)
        assertEquals(JsonNull, row.getValue("team"))
    }

    // GOOD TEST: it caught a real mistake (Nov 28 to Dec 28, 2026).
    @Test
    fun `only configured admins can map an imported owner to a configured person`() {
        val mode = rig.open(state, emptyList(), rig.config.copy(admins = listOf(ADMIN)))
        val admin = rig.keyFor(ADMIN)
        val member = rig.keyFor("member@team.example")
        val existing = buildJsonObject { put("team", "docs") }
        assertInstanceOf(ServerAnswer.Done::class.java, runBlocking { mode.personApi.set("Alice", existing) })
        val local = runBlocking { mode.keyApi.importKey(importBody("CI", "alice", team = null)) }
        assertEquals(403, assertInstanceOf(ServerAnswer.Refused::class.java, local).status.value)
        assertEquals(403, importOwner(member, "CI", "alice").statusCode())
        assertEquals(400, importOwner(admin, "CI", "unknown").statusCode())
        assertEquals(403, importOwner(admin, "CI", ADMIN).statusCode())
        assertEquals(400, importOwner(admin, "CI", "alice", team = "platform").statusCode())
        assertImported(admin, "CI", "alice", target = "ALICE")
        val listed = json(send("/server/api/keys?person=alice", admin))
        val listedKey = listed.getValue("keys").jsonArray.single().jsonObject
        assertEquals(PREFIX, listedKey.getValue("prefix").jsonPrimitive.content)
        assertEquals(200, send("/", IMPORTED_KEY).statusCode())
        assertEquals(403, send("/server/api/keys", IMPORTED_KEY).statusCode())
    }

    // GOOD TEST: it caught a real mistake (Nov 28 to Dec 28, 2026).
    @Test
    fun `plain admins require an explicit configured owner and the same address policy as email admins`() {
        val config = rig.config.copy(
            admins = listOf(ADMIN, "CI"),
            adminCidrs = listOf("127.0.0.1"),
            forwardAuth = ServerForwardAuth(),
        )
        rig.open(state, emptyList(), config)
        val admin = rig.keyFor(ADMIN)
        assertImported(admin, "ci", "ci")
        assertEquals(200, send("/server/api/keys", IMPORTED_KEY).statusCode())
        val forward = send("/server/forward-auth", IMPORTED_KEY)
        assertEquals(403, forward.statusCode())
        assertTrue(forward.headers().firstValue("X-Auth-Request-Email").isEmpty)
        rig.close()
        rig.open(state, emptyList(), config.copy(adminCidrs = listOf("203.0.113.0/24")))
        assertEquals(403, send("/server/api/keys", IMPORTED_KEY).statusCode())
        assertEquals(200, send("/", IMPORTED_KEY).statusCode())
    }

    // GOOD TEST: it caught a real mistake (Nov 28 to Dec 28, 2026).
    @Test
    fun `import refuses unsafe plain owner IDs without admitting the key`() {
        rig.open(state, emptyList(), rig.config.copy(admins = listOf(ADMIN)))
        val admin = rig.keyFor(ADMIN)
        val invalid = listOf(
            "", ".", "..", "ci/docs", "ci\\docs", "ci team", " ci", "ci ", "ci\n", "ci\u0000", "cï", "a".repeat(65),
        )
        invalid.forEachIndexed { index, owner ->
            assertEquals(400, importOwner(admin, owner).statusCode(), "invalid owner fixture $index")
        }
        assertEquals(401, send("/", IMPORTED_KEY).statusCode())
    }

    private fun assertImported(admin: String, owner: String, canonical: String, target: String? = null) {
        val response = importOwner(admin, owner, target)
        assertEquals(201, response.statusCode())
        assertEquals(canonical, json(response).getValue("person").jsonPrimitive.content)
    }

    private fun importOwner(
        admin: String,
        owner: String,
        target: String? = null,
        team: String? = null,
    ): HttpResponse<String> = send("/server/api/keys/import", admin, importBody(owner, target, team).toString())

    private fun importBody(owner: String, target: String?, team: String?): JsonObject {
        val digest = MessageDigest.getInstance("SHA-256").digest(IMPORTED_KEY.toByteArray())
        return buildJsonObject {
            put("person", owner)
            put("prefix", PREFIX)
            put("hash", HexFormat.of().formatHex(digest))
            target?.let { put("map_to_person", it) }
            team?.let { put("team", it) }
        }
    }

    private fun turn(): HttpResponse<String> = send(
        "/door/v1/messages",
        IMPORTED_KEY,
        """{"model":"box-model","messages":[{"role":"user","content":"fixture"}]}""",
    )

    private fun send(path: String, key: String, body: String? = null): HttpResponse<String> {
        val request = HttpRequest.newBuilder(URI.create("http://127.0.0.1:${rig.port}$path")).header("x-api-key", key)
        if (body != null) {
            request.header("Content-Type", "application/json").POST(HttpRequest.BodyPublishers.ofString(body))
        }
        return http.send(request.build(), HttpResponse.BodyHandlers.ofString())
    }

    private fun json(response: HttpResponse<String>): JsonObject = Json.parseToJsonElement(response.body()).jsonObject
}

private const val ADMIN = "ops@team.example"
private const val PREFIX = "fixture_ci"
private val IMPORTED_KEY = PREFIX + "_" + "f".repeat(24)
