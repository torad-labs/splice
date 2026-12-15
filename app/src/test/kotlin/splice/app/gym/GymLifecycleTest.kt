package splice.app.gym

import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import splice.app.server.ChatBoxServer
import splice.core.client.FOREGROUND_OWNER_ENV
import java.net.http.HttpRequest
import java.net.http.HttpResponse
import java.nio.file.Path
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

private const val READINESS_POLL_MS = 50L

class GymLifecycleTest {
    @Test
    fun `a connection refusal between pool probes belongs to the same native request`(@TempDir home: Path) {
        val first = ChatBoxServer("first")
        try {
            GymServer(home, first.baseUrl).run {
                val episode = GymClient(this)
                episode.enroll()
                awaitBothMembers()
                first.stop()
                assertTrue("answer-sentinel" in send(episode.native(), CHAT_BODY))
                val rows = episode.close()
                assertEquals("complete", rows.last().text("coverage"))
                assertEquals("1", rows.last().text("request_count"))
                assertEquals("2", rows.last().text("upstream_count"))
                assertEquals("1", rows.last().text("turn_count"))
                assertEquals(JsonNull, rows[1]["status"])
                assertEquals("200", rows[2].text("status"))
                assertEquals("2", rows[2].text("upstream_attempt"))
                assertEquals("ok", rows[3].text("outcome"))
                assertEquals("8", rows[3].getValue("usage").jsonObject.text("input"))
                assertTrue(rows.dropLast(1).all { it["turn_id"] == rows.first()["turn_id"] })
                assertTrue(wires.none { it.contains("x-splice-gym-", true) || episode.proof in it })
            }
        } finally {
            first.stop()
        }
    }

    private fun GymServer.awaitBothMembers() = runBlocking {
        withTimeout(10_000) {
            val get = request("/server/readiness", adminKey, listen).build()
            val model = JsonPrimitive("team-model")
            while (true) {
                val answer = client.send(get, HttpResponse.BodyHandlers.ofString())
                val pool = Json.parseToJsonElement(answer.body()).jsonObject.getValue("pools").jsonArray.single()
                val members = pool.jsonObject.getValue("members").jsonArray
                val ready = members.count { (it.jsonObject["models"] as? JsonArray)?.contains(model) == true }
                if (ready == 2) break
                delay(READINESS_POLL_MS)
            }
        }
    }

    @Test
    fun `a client leaving before provider headers stops one native request without a bill`(@TempDir home: Path) =
        GymServer(home).run {
            val episode = GymClient(this)
            episode.enroll()
            val started = CountDownLatch(1)
            val release = CountDownLatch(1)
            beforeAnswer = {
                started.countDown()
                release.await(10, TimeUnit.SECONDS)
            }
            val post = episode.native().POST(HttpRequest.BodyPublishers.ofString(CHAT_BODY)).build()
            val answer = client.sendAsync(post, HttpResponse.BodyHandlers.ofString())
            try {
                assertTrue(started.await(10, TimeUnit.SECONDS))
                assertTrue(answer.cancel(true))
                val rows = episode.close()
                assertEquals("complete", rows.last().text("coverage"))
                assertEquals(JsonNull, rows[1]["status"])
                assertEquals("stopped", rows[2].text("outcome"))
                assertEquals(JsonNull, rows[2]["usage"])
            } finally {
                release.countDown()
            }
        }

    @Test
    fun `stream headers arrive before inference and the open subscription receives its records`(@TempDir home: Path) =
        GymServer(home).run {
            val episode = GymClient(this)
            assertEquals("true", episode.enroll().text("supported"))
            episode.stream().use { input ->
                send(episode.native(), CHAT_BODY)
                send(request("${episode.path}/close"), "")
                val kinds = GymDecoder.read(input.readText()).map { it.text("kind") }
                assertEquals(listOf("request", "upstream", "turn_complete", "terminal"), kinds)
            }
        }

    @Test
    fun `a subscribed stream ends at revoke with no later bytes or terminal`(@TempDir home: Path) =
        GymServer(home).run {
            val episode = GymClient(this)
            episode.enroll()
            send(episode.native(), CHAT_BODY)
            episode.stream().use { input ->
                val kinds = List(3) { Json.parseToJsonElement(input.readLine()).jsonObject.text("kind") }
                assertEquals(listOf("request", "upstream", "turn_complete"), kinds)
                send(request("${episode.path}/stream"), status = 409)
                send(request(episode.path).DELETE())
                send(episode.native(2), CHAT_BODY)
                assertNull(input.readLine())
            }
        }

    @Test
    fun `a consumer leaving midstream retires the grant without sealing it`(@TempDir home: Path) =
        GymServer(home).run {
            val episode = GymClient(this)
            episode.enroll()
            send(episode.native(), CHAT_BODY)
            episode.stream().use { input ->
                val kinds = List(3) { Json.parseToJsonElement(input.readLine()).jsonObject.text("kind") }
                assertEquals(listOf("request", "upstream", "turn_complete"), kinds)
            }
            val get = request("${episode.path}/stream").build()
            runBlocking {
                withTimeout(10_000) {
                    while (true) {
                        val status = client.send(get, HttpResponse.BodyHandlers.discarding()).statusCode()
                        if (status == 404) break
                        assertEquals(409, status)
                        delay(READINESS_POLL_MS)
                    }
                }
            }
            assertTrue("answer-sentinel" in send(episode.native(2), CHAT_BODY))
            send(request("${episode.path}/close"), "", 404)
        }

    @Test
    fun `live server stop and start keeps the enrolled native session`(@TempDir home: Path) =
        GymServer(home).run {
            val episode = GymClient(this)
            assertEquals("true", episode.enroll().text("supported"))
            send(episode.native(), CHAT_BODY)
            val stop = send(request("/api/server/stop"), "{}")
            assertEquals("true", Json.parseToJsonElement(stop).jsonObject.text("stopped"))
            val start = send(request("/api/server/start"), "{}")
            assertEquals("true", Json.parseToJsonElement(start).jsonObject.text("started"))
            assertTrue("answer-sentinel" in send(episode.native(2), CHAT_BODY))
            val rows = episode.close()
            val ends = rows.filter { it.text("kind") == "turn_complete" }
            assertEquals(listOf("1", "2"), ends.map { it.text("attempt") })
            assertEquals(listOf("ok", "ok"), ends.map { it.text("outcome") })
            assertEquals("complete", rows.last().text("coverage"))
        }

    @Test
    fun `a native enrollment cannot borrow a stored launch owner from another process`(@TempDir home: Path) =
        GymServer(home).run {
            val owner = launch().text(FOREGROUND_OWNER_ENV)
            val episode = GymClient(this)
            val other = ProcessBuilder("sleep", "60").start()
            try {
                val form = episode.form.replace(episode.owner, owner)
                    .replace("\"launcher_pid\":${launcher.pid()}", "\"launcher_pid\":${other.pid()}")
                val denied = enroll(form)
                assertEquals("false", denied.text("supported"))
                assertEquals("owner_mismatch", denied.text("reason"))
                assertEquals("unsupported", episode.close().single().text("coverage"))
            } finally {
                other.destroyForcibly().waitFor()
            }
        }

    @Test
    fun `launcher exit ends the active stream without sealing or authorizing a new request`(@TempDir home: Path) =
        GymServer(home).run {
            val episode = GymClient(this)
            episode.enroll()
            send(episode.native(), CHAT_BODY)
            episode.stream().use { input ->
                repeat(3) { checkNotNull(input.readLine()) }
                launcher.destroyForcibly().waitFor()
                assertNull(input.readLine())
            }
            send(episode.native(2), CHAT_BODY)
            send(request("${episode.path}/close"), "", 404)
            send(request(API), GymClient(this).form, 400)
        }

    @Test
    fun `a key with the wrong owner or an unserved command cannot enroll for native evidence`(@TempDir home: Path) =
        GymServer(home).run {
            val wrong = GymClient(this)
            val denied = enroll(wrong.form.replace(PERSON, "other@example.invalid"))
            assertEquals("principal_or_command_unavailable", denied.text("reason"))
            assertEquals("unsupported", wrong.close().single().text("coverage"))
            val unknown = GymClient(this)
            assertEquals("false", enroll(unknown.form.replace("\"box\"", "\"other\"")).text("supported"))
            assertEquals("unsupported", unknown.close().single().text("coverage"))
            val valid = GymClient(this)
            valid.enroll()
            val models = request("/box/v1/models", key, listen)
                .header("x-splice-launch-owner", valid.owner)
                .header("x-splice-session-id", valid.session)
            send(valid.correlate(models))
            assertEquals("0", valid.close().single().text("request_count"))
        }
}
