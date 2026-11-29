package splice.server

import io.ktor.http.HttpStatusCode
import io.ktor.server.application.ApplicationCallPipeline
import io.ktor.server.application.call
import io.ktor.server.engine.embeddedServer
import io.ktor.server.netty.Netty
import io.ktor.server.response.respond
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.Timeout
import org.junit.jupiter.api.io.TempDir
import splice.core.testing.TestPorts
import splice.core.topology.ServerConfig
import splice.server.caller.AdminAccess
import splice.server.caller.ClientAddresses
import splice.server.load.DrainGate
import splice.server.load.ServerLoad
import splice.server.path.RequestPaths
import splice.server.web.KeyLifecycleRoute
import splice.share.RefusalVoice
import java.net.URI
import java.net.http.HttpClient
import java.net.http.HttpRequest
import java.net.http.HttpResponse
import java.nio.file.Path

internal class ServerKeyLifecycleRouteTest {
    @TempDir lateinit var folder: Path

    private val port = TestPorts.reserve()
    private val http = HttpClient.newHttpClient()

    @Test
    @Timeout(15)
    fun `key status and events require admin headers and carry no key metadata`() {
        val keys = ServerKeys(folder.resolve("keys.json"), Dispatchers.IO, SetClock())
        val admin = runBlocking { keys.mint(KeyRequest(ADMIN)) }
        val owner = runBlocking { keys.mint(KeyRequest("ci", device = "a private fixture label")) }
        val config = ServerConfig(admins = listOf(ADMIN), adminCidrs = listOf("127.0.0.1"))
        val load = ServerLoad(config.limits, UpstreamApi(object : HeadUpstreams {}))
        val access = AdminAccess(config, ClientAddresses(emptyList()))
        val routes = KeyLifecycleRoute(keys, access, RefusalVoice("fixture"), DrainGate(load))
        val paths = RequestPaths()
        val server = embeddedServer(Netty, host = "127.0.0.1", port = port) {
            intercept(ApplicationCallPipeline.Call) {
                val path = paths.read(call)
                if (path == null || !routes.answered(call, path)) call.respond(HttpStatusCode.NotFound)
            }
        }.start(wait = false)
        try {
            assertEquals(401, request(STATUS).statusCode())
            assertEquals(403, request(STATUS, owner.reveal()).statusCode())
            assertEquals(403, request(EVENTS, owner.reveal()).statusCode())
            val status = request(STATUS, admin.reveal())
            assertEquals(200, status.statusCode())
            val fields = Json.parseToJsonElement(status.body()).jsonObject
            assertEquals(setOf("live", "active_generation", "revoked_at"), fields.keys)
            val events = http.send(httpRequest(EVENTS, admin.reveal()), HttpResponse.BodyHandlers.ofLines())
            assertEquals(200, events.statusCode())
            events.body().use { lines ->
                val wire = lines.iterator()
                assertEquals("event: resync", wire.next())
                assertEquals("data: {}", wire.next())
                assertEquals("", wire.next())
                runBlocking { keys.revoke(owner.row.prefix) }
                assertEquals("event: revoke", wire.next())
                val changed = wire.next()
                assertTrue("\"person\":\"ci\"" in changed)
                assertFalse(owner.row.prefix in changed)
                assertFalse(owner.row.hash in changed)
            }
            val after = Json.parseToJsonElement(request(STATUS, admin.reveal()).body()).jsonObject
            assertEquals("false", after.getValue("live").jsonPrimitive.content)
            assertNull(keys.list(ADMIN).single().lastUsedAt)
        } finally {
            server.stop(0, 0)
        }
    }

    private fun request(path: String, key: String? = null): HttpResponse<String> =
        http.send(httpRequest(path, key), HttpResponse.BodyHandlers.ofString())

    private fun httpRequest(path: String, key: String?): HttpRequest {
        val request = HttpRequest.newBuilder(URI.create("http://127.0.0.1:$port$path"))
        key?.let { request.header("Authorization", "Bearer $it") }
        return request.build()
    }
}

private const val ADMIN = "ops@team.example"
private const val STATUS = "/server/people/CI/status"
private const val EVENTS = "/server/keys/events"
