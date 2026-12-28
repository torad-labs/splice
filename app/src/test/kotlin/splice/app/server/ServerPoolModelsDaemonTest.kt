package splice.app.server

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.net.http.HttpResponse
import java.nio.file.Path
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import kotlin.time.Duration.Companion.milliseconds

internal class ServerPoolModelsDaemonTest {
    @TempDir
    lateinit var dir: Path

    // GOOD TEST: it caught a real mistake (Nov 28 to Dec 28, 2026).
    @Test
    fun `head free model list and lookup use ordered live rows including an authoritative empty roster`() = runTest {
        withContext(Dispatchers.Default) {
            val a = ChatBoxServer("a-box", onModels = {
                """{"data":[{"id":"vendor/a","owned_by":"a-box","custom":{"keep":true}}]}"""
            })
            val b = ChatBoxServer("b-box", onModels = {
                """{"models":[{"id":"vendor/b"},{"id":"vendor/a","owned_by":"b-box"}]}"""
            })
            val empty = ChatBoxServer("empty", onModels = { """{"data":[]}""" })
            val server = DynamicUpstreamsServer(dir, headless = true)
            try {
                server.writeUpstreams(members(a, b))
                server.start()
                val rows = awaitRows(server, listOf("vendor/a", "vendor/b"))
                assertEquals("a-box", rows[0].getValue("owned_by").jsonPrimitive.content)
                assertTrue("custom" in rows[0])
                val one = server.openAiModels("vendor/a")
                assertEquals(200, one.statusCode(), one.body())
                assertEquals(rows[0], Json.parseToJsonElement(one.body()))
                assertBox(server.turn(CHAT_PATH, model = "vendor/b"), "b-box")

                server.writeUpstreams(members(empty))
                awaitRows(server, emptyList())
                // The old members leave the list before the new one's own list is read, and until then a lookup is a 503.
                withTimeout(10_000) {
                    while (server.openAiModels("vendor/a").statusCode() == 503) delay(50.milliseconds)
                }
                assertEquals(404, server.openAiModels("vendor/a").statusCode())
                assertEquals(404, server.turn(CHAT_PATH, model = "vendor/a").statusCode())
            } finally {
                server.close()
                a.stop()
                b.stop()
                empty.stop()
            }
        }
    }

    @Test
    fun `capacity and failover are limited to members that currently serve the requested model`() = runTest {
        withContext(Dispatchers.Default) {
            val held = CountDownLatch(1)
            val release = CountDownLatch(1)
            val a = ChatBoxServer("a-box", onModels = { """[{"id":"a"}]""" }, onChat = {
                held.countDown()
                release.await(10, TimeUnit.SECONDS)
            })
            val b = ChatBoxServer("b-box", onModels = { """[{"id":"b"}]""" })
            val server = DynamicUpstreamsServer(dir, headless = true, maxAtMember = 1)
            try {
                server.writeUpstreams(members(a, b))
                server.start()
                awaitRows(server, listOf("a", "b"))

                val first = server.turnAsync(CHAT_PATH, model = "a")
                assertTrue(held.await(10, TimeUnit.SECONDS))
                val full = server.turn(CHAT_PATH, model = "a")
                assertEquals(429, full.statusCode(), full.body())
                assertBox(server.turn(CHAT_PATH, model = "b"), "b-box")
                release.countDown()
                assertBox(first.get(10, TimeUnit.SECONDS), "a-box")

                a.stop()
                val down = server.turn(CHAT_PATH, model = "a")
                assertTrue(down.statusCode() in 400..599, down.body())
                assertFalse("answer from b-box" in down.body())
            } finally {
                release.countDown()
                server.close()
                a.stop()
                b.stop()
            }
        }
    }

    private fun members(vararg boxes: ChatBoxServer): String = boxes.mapIndexed { at, box ->
        """{"name":"gpu-$at","url":"${box.baseUrl}"}"""
    }.joinToString(",", "[", "]")

    private suspend fun awaitRows(server: DynamicUpstreamsServer, ids: List<String>): List<JsonObject> =
        withTimeout(10_000) {
            var rows = modelRows(server)
            while (rows == null || rows.map { it.getValue("id").jsonPrimitive.content } != ids) {
                delay(50.milliseconds)
                rows = modelRows(server)
            }
            rows
        }

    private fun modelRows(server: DynamicUpstreamsServer): List<JsonObject>? {
        val reply = server.openAiModels()
        if (reply.statusCode() == 503) return null
        assertEquals(200, reply.statusCode(), reply.body())
        return Json.parseToJsonElement(reply.body()).jsonObject.getValue("data").jsonArray.map { it.jsonObject }
    }

    private fun assertBox(reply: HttpResponse<String>, expected: String) {
        assertEquals(200, reply.statusCode(), reply.body())
        assertTrue("answer from $expected" in reply.body(), reply.body())
    }
}

private const val CHAT_PATH = "/v1/chat/completions"
