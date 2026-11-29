package splice.app.server

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNotEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.nio.file.Path
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import kotlin.time.Duration.Companion.milliseconds

internal class ServerReadinessDaemonTest {
    @TempDir
    lateinit var dir: Path

    @Test
    fun `readiness replaces model evidence when the same member name gets a new address`() = runTest {
        withContext(Dispatchers.Default) {
            val release = CountDownLatch(1)
            val old = ChatBoxServer("old", onModels = {
                """{"data":[{"id":"vendor/old:latest","secret":"do not publish"},{"id":"https://private.invalid"}]}"""
            })
            val replacement = ChatBoxServer("replacement", onModels = {
                release.await(10, TimeUnit.SECONDS)
                """{"data":[]}"""
            })
            val server = DynamicUpstreamsServer(dir)
            try {
                server.writeUpstreams(memberAt(old.baseUrl))
                server.start()
                val admin = server.mint("ops@team.example")
                val first = awaitModels(server, admin, JsonArray(listOf(JsonPrimitive("vendor/old:latest"))))
                assertFalse("do not publish" in first.toString())

                server.writeUpstreams(memberAt(replacement.baseUrl))
                val unknown = awaitModels(server, admin, JsonNull)
                assertNotEquals(first["generation"], unknown["generation"])
                assertEquals(JsonPrimitive("ready"), unknown["readiness"])

                release.countDown()
                val empty = awaitModels(server, admin, JsonArray(emptyList()))
                assertEquals(unknown["generation"], empty["generation"])
                assertEquals(JsonPrimitive("ready"), empty["readiness"])
            } finally {
                release.countDown()
                server.close()
                old.stop()
                replacement.stop()
            }
        }
    }

    @Test
    fun `opted out pool is ready and serves native and translated models without roster evidence`() = runTest {
        withContext(Dispatchers.Default) {
            val box = ChatBoxServer("legacy", onModels = { """{"data":[{"id":"other-model"}]}""" })
            val server = DynamicUpstreamsServer(dir, headless = true, disableDiscovery = true)
            try {
                server.writeUpstreams(memberAt(box.baseUrl))
                server.start()
                val member = awaitModels(server, server.mint("ops@team.example"), JsonNull)
                assertEquals(JsonPrimitive("ready"), member["readiness"])
                val reply = server.turn("/v1/chat/completions", model = "team-model")
                assertEquals(200, reply.statusCode(), reply.body())
                assertTrue("answer from legacy" in reply.body(), reply.body())
                val translated = server.doorTurn("team-model")
                assertEquals(200, translated.statusCode(), translated.body())
                assertTrue("answer from legacy" in translated.body(), translated.body())
            } finally {
                server.close()
                box.stop()
            }
        }
    }

    private fun memberAt(url: String): String = """[{"name":"gpu","url":"$url"}]"""

    private suspend fun awaitModels(server: DynamicUpstreamsServer, admin: String, models: JsonElement): JsonObject =
        withTimeout(10_000) {
            var member = readyMember(server, admin)
            while (member == null || member["models"] != models) {
                delay(50.milliseconds)
                member = readyMember(server, admin)
            }
            member
        }

    private fun readyMember(server: DynamicUpstreamsServer, admin: String): JsonObject? {
        val reply = server.readiness(admin)
        if (reply.statusCode() == 503) return null
        assertEquals(200, reply.statusCode(), reply.body())
        assertFalse("127.0.0.1" in reply.body())
        return Json.parseToJsonElement(reply.body()).jsonObject
            .getValue("pools").jsonArray.single().jsonObject.getValue("members").jsonArray.single().jsonObject
    }
}
