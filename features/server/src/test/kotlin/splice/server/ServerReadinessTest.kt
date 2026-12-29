package splice.server

import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import splice.core.pool.UpstreamPool
import splice.core.topology.UpstreamConfig
import splice.core.util.LogSink
import splice.server.pool.PoolMemberObservation
import splice.server.pool.PoolModelRow
import splice.server.pool.PoolObservation
import splice.server.profile.ServerMode
import splice.server.relay.HeadUpstreams
import splice.server.routes.ServerAnswer
import java.net.URI
import java.net.http.HttpClient
import java.net.http.HttpRequest
import java.net.http.HttpResponse
import java.nio.file.Path

internal class ServerReadinessTest {
    @TempDir
    lateinit var state: Path

    @Test
    fun `readiness neither records usage nor rotates older admin sign-ins`() = runTest {
        val clock = SetClock()
        val rig = ServerRig(clock = clock)
        val mode = rig.open(state, emptyList(), rig.config.copy(admins = listOf(ADMIN)))
        try {
            val older = signin(mode)
            clock.pass(1)
            val admin = signin(mode)
            val ordinary = rig.keyFor("member")
            HttpClient.newHttpClient().use { http ->
                assertEquals(401, request(http, rig.port).statusCode())
                assertEquals(401, request(http, rig.port, "not-a-key").statusCode())
                assertEquals(403, request(http, rig.port, ordinary).statusCode())
                val allowed = request(http, rig.port, admin)
                assertEquals(200, allowed.statusCode(), allowed.body())
                assertEquals("no-store", allowed.headers().firstValue("Cache-Control").orElse(""))
                assertEquals("""{"ready":true,"draining":false,"pools":[]}""", allowed.body())
                assertEquals(200, request(http, rig.port, older).statusCode())
            }
            val rows = (mode.keyApi.list(person = null) as ServerAnswer.Done).body.getValue("keys").jsonArray
            val people = rows.map { it.jsonObject.getValue("person").jsonPrimitive.content }
            assertEquals(listOf(ADMIN, ADMIN, "member"), people.sorted())
            assertTrue(rows.all { it.jsonObject.getValue("last_used_at") == JsonNull })
        } finally {
            rig.close()
        }
    }

    @Test
    fun `readiness denies a real admin key outside the allowed client CIDR even with spoofed forwarding`() {
        val rig = ServerRig()
        val config = rig.config.copy(admins = listOf(ADMIN), adminCidrs = listOf("203.0.113.0/24"))
        rig.open(state, emptyList(), config)
        try {
            HttpClient.newHttpClient().use { http ->
                val reply = request(http, rig.port, rig.keyFor(ADMIN), forwarded = "203.0.113.42")
                assertEquals(403, reply.statusCode(), reply.body())
                assertFalse("pools" in reply.body())
            }
        } finally {
            rig.close()
        }
    }

    @Test
    fun `a pending or down pool is unavailable even when startup health was optimistic`() {
        val pool = UpstreamPool("box", listOf(UpstreamConfig("gpu", "https://private.invalid/api")), LogSink {})
        val upstreams = object : HeadUpstreams {
            override fun all(): List<UpstreamPool> = listOf(pool)
        }
        val rig = ServerRig(upstreams = upstreams)
        rig.open(state, emptyList(), rig.config.copy(admins = listOf(ADMIN)))
        try {
            val admin = rig.keyFor(ADMIN)
            HttpClient.newHttpClient().use { http ->
                val pending = request(http, rig.port, admin)
                assertEquals(503, pending.statusCode(), pending.body())
                assertEquals("not_checked", member(pending).getValue("readiness").jsonPrimitive.content)
                assertEquals("true", member(pending).getValue("healthy").jsonPrimitive.content)
                assertEquals(JsonNull, member(pending).getValue("models"))
                assertFalse("private.invalid" in pending.body())

                pool.checked(pool.probeStates.single().identity, healthy = false, said = "raw upstream error")
                val down = request(http, rig.port, admin)
                assertEquals(503, down.statusCode(), down.body())
                assertEquals("down", member(down).getValue("readiness").jsonPrimitive.content)
                assertEquals("false", member(down).getValue("healthy").jsonPrimitive.content)
                assertFalse("raw upstream error" in down.body())
            }
        } finally {
            rig.close()
        }
    }

    @Test
    fun `an authoritative pool with no displayable models is not ready`() {
        val pool = UpstreamPool("box", listOf(UpstreamConfig("gpu", "https://upstream.invalid/api")), LogSink {})
        pool.checked(pool.probeStates.single().identity, healthy = true, said = "ready")
        val upstreams = object : HeadUpstreams {
            override fun all(): List<UpstreamPool> = listOf(pool)

            override fun modelSnapshot(provider: String): PoolObservation = PoolObservation(
                provider,
                listOf(
                    PoolMemberObservation(
                        pool.probeStates.single(),
                        listOf(PoolModelRow("https://private.invalid")),
                    ),
                ),
            )
        }
        val rig = ServerRig(upstreams = upstreams)
        rig.open(state, emptyList(), rig.config.copy(admins = listOf(ADMIN)))
        try {
            HttpClient.newHttpClient().use { http ->
                val reply = request(http, rig.port, rig.keyFor(ADMIN))
                assertEquals(503, reply.statusCode(), reply.body())
                assertEquals(JsonNull, member(reply).getValue("models"))
                assertEquals("ready", member(reply).getValue("readiness").jsonPrimitive.content)
                assertFalse("private.invalid" in reply.body())
            }
        } finally {
            rig.close()
        }
    }

    private suspend fun signin(mode: ServerMode): String =
        (mode.keyApi.signedIn(ADMIN, "station", days = 1) as ServerAnswer.Done)
            .body.getValue("key").jsonPrimitive.content

    private fun member(reply: HttpResponse<String>) = Json.parseToJsonElement(reply.body()).jsonObject
        .getValue("pools").jsonArray.single().jsonObject.getValue("members").jsonArray.single().jsonObject

    private fun request(
        http: HttpClient,
        port: Int,
        key: String? = null,
        forwarded: String? = null,
    ): HttpResponse<String> {
        val request = HttpRequest.newBuilder(URI.create("http://127.0.0.1:$port/server/readiness"))
        key?.let { request.header("Authorization", "Bearer $it") }
        forwarded?.let { request.header("X-Forwarded-For", it) }
        return http.send(request.build(), HttpResponse.BodyHandlers.ofString())
    }
}

private const val ADMIN = "ops"
