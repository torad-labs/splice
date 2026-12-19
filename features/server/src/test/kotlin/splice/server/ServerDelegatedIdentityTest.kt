package splice.server

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertInstanceOf
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import splice.core.topology.ServerForwardAuth
import splice.server.caller.DelegationDenial
import splice.server.caller.DelegationVerdict
import splice.server.profile.KeyRequest
import splice.server.profile.KeyVerdict
import splice.server.profile.ServerKey
import splice.server.profile.ServerKeys
import splice.server.routes.KeyApi
import splice.server.routes.ServerAnswer
import java.net.URI
import java.net.http.HttpClient
import java.net.http.HttpRequest
import java.net.http.HttpResponse
import java.nio.file.Path

internal class ServerDelegatedIdentityTest {
    @TempDir lateinit var folder: Path

    private val clock = SetClock()

    @Test
    fun `an operator-issued service key survives restart without acquiring ordinary powers`(): Unit = runBlocking {
        val keys = openStore()
        val api = KeyApi(keys, {})
        val bearer = issued(api, grant(TARGET))
        val target = keys.mint(KeyRequest(TARGET))
        val reopened = openStore()

        assertEquals(KeyVerdict.Unknown, reopened.verify(bearer))
        assertEquals(KeyVerdict.Unknown, reopened.admit(bearer))
        assertFalse(reopened.status(ACTOR).live)
        val result = reopened.delegation(bearer, listOf(TARGET))
        val granted = assertInstanceOf(DelegationVerdict.Granted::class.java, result)
        assertEquals(ACTOR, granted.principal.actor.person)
        assertEquals(TARGET, granted.principal.person)
        assertEquals(target.row.person, granted.principal.person)
        assertEquals("delegated", granted.principal.usageDevice)
        reopened.revokePerson(TARGET)
        assertRefused(DelegationDenial.UnavailableTarget, reopened.delegation(bearer, listOf(TARGET)))
    }

    @Test
    fun `ordinary keys and out-of-grant or malformed targets dispatch no delegated identity`(): Unit = runBlocking {
        val keys = openStore()
        val api = KeyApi(keys, {})
        val bearer = issued(api, grant(TARGET))
        val ordinary = keys.mint(KeyRequest(ACTOR))
        keys.mint(KeyRequest(TARGET))
        keys.mint(KeyRequest("alternate"))
        assertRefused(DelegationDenial.NotService, keys.delegation(ordinary.reveal(), listOf(TARGET)))
        assertRefused(DelegationDenial.UnavailableTarget, keys.delegation(bearer, listOf("alternate")))
        assertRefused(DelegationDenial.InvalidTarget, keys.delegation(bearer, listOf(TARGET, TARGET)))
        assertRefused(DelegationDenial.InvalidTarget, keys.delegation(bearer, listOf(" $TARGET")))
        assertRefused(DelegationDenial.InvalidTarget, keys.delegation(bearer, listOf("a".repeat(129))))
        assertRefused(DelegationDenial.InvalidTarget, keys.delegation(bearer, emptyList()))
        assertNull(keys.list(ACTOR).first { it.service != null }.lastUsedAt)
    }

    @Test
    fun `service creation rejects missing scope and noncanonical targets`(): Unit = runBlocking {
        val keys = openStore()
        val api = KeyApi(keys, {})
        val asked = listOf(grant(), grant("ALICE"), grant("alice,ci"), grant("a".repeat(129)))
        asked.forEach { assertInstanceOf(ServerAnswer.Refused::class.java, api.create(it)) }
        val noKind = buildJsonObject {
            put("person", ACTOR)
            put("allowed_targets", buildJsonArray { add(JsonPrimitive(TARGET)) })
        }
        assertInstanceOf(ServerAnswer.Refused::class.java, api.create(noKind))
        val importBody = JsonObject(
            grant(TARGET) + ("prefix" to JsonPrimitive("fixture-import")) + ("hash" to JsonPrimitive("a".repeat(64))),
        )
        assertInstanceOf(ServerAnswer.Refused::class.java, api.importKey(importBody))
        assertEquals(emptyList<ServerKey>(), keys.list())
        val ordinary = issued(api, buildJsonObject { put("person", ACTOR) })
        assertInstanceOf(KeyVerdict.Admitted::class.java, keys.verify(ordinary))
        assertRefused(DelegationDenial.NotService, keys.delegation(ordinary, listOf(TARGET)))
    }

    @Test
    fun `even when its owner is an admin a service key cannot administer or open dashboards`() {
        val rig = ServerRig(clock = clock)
        val config = rig.config.copy(admins = listOf(ACTOR), forwardAuth = ServerForwardAuth(allow = listOf(ACTOR)))
        rig.open(folder, emptyList(), config)
        try {
            val ordinary = rig.keyFor(ACTOR)
            val member = rig.keyFor(TARGET)
            val body = grant(TARGET).toString()
            assertEquals(403, request(rig, "/server/api/keys", member, body).statusCode())
            val created = request(rig, "/server/api/keys", ordinary, body)
            assertEquals(201, created.statusCode())
            val row = Json.parseToJsonElement(created.body()).jsonObject
            val key = row.getValue("key").jsonPrimitive.content
            assertEquals("service", row.getValue("kind").jsonPrimitive.content)
            assertEquals(401, request(rig, "/server/api/keys", key).statusCode())
            assertEquals(401, request(rig, "/server/forward-auth", key).statusCode())
            assertEquals(401, request(rig, "/", key).statusCode())
        } finally {
            rig.close()
        }
    }

    private fun openStore(): ServerKeys = ServerKeys(folder.resolve("keys.json"), Dispatchers.IO, clock)

    private suspend fun issued(api: KeyApi, body: JsonObject): String =
        assertInstanceOf(ServerAnswer.Done::class.java, api.create(body)).body.getValue("key").jsonPrimitive.content

    private fun assertRefused(denial: DelegationDenial, result: DelegationVerdict) {
        assertEquals(denial, assertInstanceOf(DelegationVerdict.Refused::class.java, result).denial)
    }

    private fun grant(vararg targets: String): JsonObject = buildJsonObject {
        put("person", ACTOR)
        put("kind", "service")
        put("allowed_targets", buildJsonArray { targets.forEach { add(JsonPrimitive(it)) } })
    }

    private fun request(rig: ServerRig, path: String, key: String, body: String? = null): HttpResponse<String> {
        val request = HttpRequest.newBuilder(URI.create("http://127.0.0.1:${rig.port}$path"))
            .header("Authorization", "Bearer $key")
        if (body != null) {
            request.header("Content-Type", "application/json").POST(HttpRequest.BodyPublishers.ofString(body))
        }
        return HttpClient.newHttpClient().send(request.build(), HttpResponse.BodyHandlers.ofString())
    }
}

private const val ACTOR = "service@team.example"
private const val TARGET = "alice"
