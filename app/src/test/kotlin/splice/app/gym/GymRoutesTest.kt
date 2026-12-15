package splice.app.gym

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.jsonObject
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import splice.core.client.AGENT_HEADER
import splice.core.client.PARENT_AGENT_HEADER
import splice.core.client.SESSION_HEADER
import java.net.http.HttpRequest
import java.nio.file.Path
import java.util.UUID

private const val STREAM = """{"model":"team-model","stream":true,"messages":[{"role":"user","content":"hello"}]}"""
private const val STATUS = "status"
private const val OWNER = "x-splice-launch-owner"

class GymRoutesTest {
    @Test
    fun `only management can enroll subscribe revoke and close and an unsupported probe invents no work`(
        @TempDir home: Path,
    ) = GymServer(home).run {
        val episode = GymClient(this, "responses")
        listOf(key, console).forEach { send(request(API, it), episode.form, 401) }
        send(request(API), episode.form.padEnd(16 * 1024 + 1), 400)
        send(request(API), episode.form.dropLast(1) + ""","extra":1}""", 400)
        send(request(API), episode.form.dropLast(1) + ""","ingress":"lan"}""", 400)
        val daemon = ProcessHandle.current().pid().toString()
        send(request(API), episode.form.replace(launcher.pid().toString(), daemon), 400)
        val grant = episode.enroll()
        assertEquals("false", grant.text("supported"))
        assertEquals("unsupported_ingress", grant.text("reason"))
        send(request(API), episode.form, 409)
        listOf(key, console).forEach { token ->
            send(request("${episode.path}/stream", token), status = 401)
            send(request("${episode.path}/close", token), "", 401)
            send(request(episode.path, token).DELETE(), status = 401)
        }
        val only = episode.close().single()
        assertEquals("unsupported", only.text("coverage"))
        assertEquals("0", only.text("upstream_count"))
        assertEquals("0", only.text("turn_count"))
        assertEquals("0", only.text("request_count"))
    }

    @Test
    fun `native admission excludes forged and ambiguous correlation without changing ordinary inference`(
        @TempDir home: Path,
    ) = GymServer(home).run {
        val episode = GymClient(this)
        send(episode.native(), CHAT_BODY)
        val grant = episode.enroll()
        assertEquals("true", grant.text("supported"))
        send(request(CHAT_PATH, key, listen).header("x-splice-label", "gym"), CHAT_BODY)
        send(episode.native().setHeader("Authorization", "Bearer ${episode.proof}"), CHAT_BODY, 401)
        val invalid = listOf(
            OWNER to "wrong-owner",
            "x-splice-session-id" to UUID.randomUUID().toString(),
            "x-splice-gym-attempt" to "5",
            "x-splice-gym-decision" to "0",
            "x-splice-gym-decision" to "4097",
            "x-splice-gym-request-id" to "not-a-uuid",
            "x-splice-gym-run-id" to episode.id,
            "x-splice-gym-proof" to "forged-sentinel",
            AGENT_HEADER to "worker",
            PARENT_AGENT_HEADER to "parent",
            "X-Forwarded-For" to "192.0.2.1",
        )
        invalid.forEach { (name, value) ->
            assertTrue("answer-sentinel" in send(episode.native().setHeader(name, value), CHAT_BODY))
        }
        send(episode.native().header("x-splice-gym-attempt", "1"), CHAT_BODY)
        val once = episode.native()
        send(once, CHAT_BODY)
        send(once, CHAT_BODY)
        val rows = episode.close()
        assertEquals("1", rows.last().text("request_count"))
        assertEquals("ok", rows[2].text("outcome"))
        privacy(this, episode, rows)
    }

    @Test
    fun `delegated inference succeeds but cannot use the target person's native grant`(@TempDir home: Path) =
        GymServer(home).run {
            val episode = GymClient(this)
            assertEquals("true", episode.enroll().text("supported"))
            val form = """{"person":"service@example.invalid","kind":"service","allowed_targets":["$PERSON"]}"""
            val issued = send(request("/server/api/keys", key, listen), form, 201)
            val service = Json.parseToJsonElement(issued).jsonObject.text("key")
            val delegated = episode.native()
                .setHeader("Authorization", "Bearer $service")
                .header("X-Splice-On-Behalf-Of", PERSON)
            assertTrue("answer-sentinel" in send(delegated, CHAT_BODY))
            val rows = episode.close()
            assertEquals("complete", rows.single().text("coverage"))
            assertEquals("0", rows.single().text("request_count"))
            privacy(this, episode, rows)
        }

    @Test
    fun `a native throttle ends the first request and the client retry starts a fresh turn`(@TempDir home: Path) =
        GymServer(home).run {
            val episode = GymClient(this)
            episode.enroll()
            throttle.set(true)
            send(episode.native(), CHAT_BODY, 429)
            val model = send(episode.native(2), STREAM)
            assertTrue("answer-sentinel" in model)
            assertFalse(episode.proof in model || "x-splice-gym-" in model || episode.owner in model)
            val rows = episode.close()
            assertEquals(7, rows.size)
            assertEquals("429", rows[1].text(STATUS))
            assertEquals("error", rows[2].text("outcome"))
            assertEquals(JsonNull, rows[2]["usage"])
            assertEquals("2", rows[3].text("attempt"))
            assertFalse(rows.first()["request_id"] == rows[3]["request_id"])
            assertFalse(rows.first()["turn_id"] == rows[3]["turn_id"])
            assertEquals("1", rows[4].text("upstream_attempt"))
            assertEquals("200", rows[4].text(STATUS))
            assertUsage(rows[5])
            assertEquals("2", rows.last().text("turn_count"))
            privacy(this, episode, rows)
        }

    @Test
    fun `a whole answer needs both measurements and a truncated stream never reports a bill`(@TempDir home: Path) =
        GymServer(home).run {
            val episode = GymClient(this)
            episode.enroll()
            send(episode.native(), CHAT_BODY)
            cutoff = true
            send(episode.native(2), STREAM)
            usage = """"usage":{"prompt_tokens":9}"""
            send(episode.native(3), CHAT_BODY)
            usage = ""
            empty = true
            send(episode.native(4), CHAT_BODY)
            val ends = episode.close().filter { it.text("kind") == "turn_complete" }
            assertUsage(ends.first())
            assertEquals(listOf("ok", "error", "ok", "empty"), ends.map { it.text("outcome") })
            assertTrue(ends.drop(1).all { it["usage"] == JsonNull })
        }

    @Test
    fun `cache omission differs from measured zero and an invalid bill is never clamped`(@TempDir home: Path) =
        GymServer(home).run {
            val episode = GymClient(this)
            episode.enroll()
            val base = """"usage":{"prompt_tokens":8,"completion_tokens":2"""
            usage = "$base}"
            send(episode.native(), CHAT_BODY)
            usage = """$base,"cached_tokens":0}"""
            send(episode.native(2), CHAT_BODY)
            usage = """$base,"cached_tokens":9}"""
            send(episode.native(3), CHAT_BODY)
            usage = """"usage":{"prompt_tokens":9007199254740992,"completion_tokens":2,"cached_tokens":1}"""
            send(episode.native(4), CHAT_BODY)
            val bills = episode.close().filter { it.text("kind") == "turn_complete" }.map { it.getValue("usage") }
            assertEquals(JsonNull, bills[0])
            assertEquals("0", bills[1].jsonObject.text("cacheRead"))
            assertEquals(JsonNull, bills[2])
            assertEquals(JsonNull, bills[3])
        }

    @Test
    fun `a negative cache count cannot turn into a measured zero`(@TempDir home: Path) = GymServer(home).run {
        val episode = GymClient(this)
        episode.enroll()
        usage = """"usage":{"prompt_tokens":8,"completion_tokens":2,"prompt_tokens_details":{"cached_tokens":-1}}"""
        assertTrue("answer-sentinel" in send(episode.native(), CHAT_BODY))
        val ended = episode.close().single { it.text("kind") == "turn_complete" }
        assertEquals("ok", ended.text("outcome"))
        assertEquals(JsonNull, ended["usage"])
    }

    @Test
    fun `one small queue cannot block inference or lose the terminal`(@TempDir home: Path) = GymServer(home).run {
        val episode = GymClient(this, capacity = 2)
        episode.enroll()
        repeat(2) { assertTrue("answer-sentinel" in send(episode.native(it + 1), CHAT_BODY)) }
        val rows = episode.close()
        assertEquals(listOf("1", "2", "7"), rows.map { it.text("seq") })
        assertEquals("lost", rows.last().text("coverage"))
        assertEquals("2", rows.last().text("upstream_count"))
        assertEquals("2", rows.last().text("turn_count"))
    }

    @Test
    fun `revocation burns the session and proof as well as queued records`(@TempDir home: Path) =
        GymServer(home).run {
            val episode = GymClient(this)
            episode.enroll()
            send(episode.native(), CHAT_BODY)
            val deleted = send(request(episode.path).DELETE())
            assertEquals("revoked", Json.parseToJsonElement(deleted).jsonObject.text(STATUS))
            send(request("${episode.path}/stream"), status = 404)
            send(request(API), episode.form.replace(episode.id, UUID.randomUUID().toString()), 409)
            val other = GymClient(this)
            other.enroll()
            send(episode.native(), CHAT_BODY)
            send(other.native().setHeader("x-splice-gym-proof", episode.proof), CHAT_BODY)
            assertEquals("0", other.close().single().text("request_count"))
        }

    private fun assertUsage(end: JsonObject) {
        assertEquals("ok", end.text("outcome"))
        val usage = end.getValue("usage").jsonObject
        assertEquals("8", usage.text("input"))
        assertEquals("2", usage.text("output"))
        assertEquals("3", usage.text("cacheRead"))
        assertEquals("0", usage.text("cacheWrite"))
    }

    private fun privacy(server: GymServer, episode: GymClient, rows: List<JsonObject>) {
        val secrets = listOf(
            "-sentinel",
            episode.owner,
            episode.session,
            server.key,
            server.mgmt,
            episode.proof,
            "http://",
            PERSON,
        )
        assertTrue(secrets.none { it in rows.toString() })
        assertTrue(server.wires.isNotEmpty())
        assertTrue(server.wires.none { it.contains("x-splice-gym-", true) || episode.proof in it })
        assertTrue(server.logs.none { episode.proof in it })
    }

    @Test
    fun `an opted out launcher cannot be claimed even by a second recipe on that PID`(@TempDir home: Path) =
        GymServer(home).run {
            val episode = GymClient(this, "messages")
            episode.enroll()
            listOf(launch("1"), launch()).forEach { env ->
                val headers = env.text("ANTHROPIC_CUSTOM_HEADERS")
                assertFalse(headers.contains("x-splice-mod-proof", true))
                val builder = request("/door/v1/messages", env.text("ANTHROPIC_AUTH_TOKEN"))
                headers.lines().forEach { builder.header(it.substringBefore(':'), it.substringAfter(':').trim()) }
                val metadata = """{"user_id":"{\"session_id\":\"${episode.session}\"}"}"""
                val model = env.text("ANTHROPIC_MODEL")
                val body = """{"model":"$model","max_tokens":32,"metadata":$metadata,""" +
                    """"messages":[{"role":"user","content":"hello"}]}"""
                val message = episode.correlate(builder.header(SESSION_HEADER, episode.session))
                assertTrue("answer-sentinel" in send(message, body))
            }
            assertEquals("0", episode.close().single().text("request_count"))
        }

    @Test
    fun `only the claimed local messages route observes an internal throttle retry with no mod installed`(
        @TempDir home: Path,
    ) = GymServer(home).run {
        val episode = GymClient(this, "messages")
        episode.enroll()
        val env = launch()
        val metadata = """{"user_id":"{\"session_id\":\"${episode.session}\"}"}"""
        val model = env.text("ANTHROPIC_MODEL")
        val body = """{"model":"$model","max_tokens":32,"metadata":$metadata,""" +
            """"messages":[{"role":"user","content":"prompt-sentinel"}]}"""
        val headers = env.text("ANTHROPIC_CUSTOM_HEADERS").lines()
        fun call(path: String = "/door/v1/messages"): HttpRequest.Builder {
            val builder = request(path, env.text("ANTHROPIC_AUTH_TOKEN"))
            headers.forEach { builder.header(it.substringBefore(':'), it.substringAfter(':').trim()) }
            return episode.correlate(builder.header(SESSION_HEADER, episode.session))
        }
        send(call("/desktop/v1/messages"), body)
        send(call().setHeader(OWNER, UUID.randomUUID().toString()), body)
        send(call().setHeader(SESSION_HEADER, UUID.randomUUID().toString()), body)
        send(call(), body.replace(episode.session, UUID.randomUUID().toString()))
        send(call().header(AGENT_HEADER, "worker"), body)
        send(call().header(PARENT_AGENT_HEADER, "parent"), body)
        send(call().header("Forwarded", "for=192.0.2.1"), body)
        send(call().setHeader("x-splice-mod-proof", "not-a-claim"), body)
        send(call().setHeader("x-splice-gym-proof", "not-a-grant"), body)
        send(call().header(SESSION_HEADER, episode.session), body)
        send(call(), body.replace(metadata, "{}"))
        throttle.set(true)
        assertTrue("answer-sentinel" in send(call(), body))
        val rows = episode.close()
        assertEquals("1", rows.last().text("request_count"))
        assertEquals("429", rows[1].text(STATUS))
        assertEquals("200", rows[2].text(STATUS))
        assertEquals("2", rows[2].text("upstream_attempt"))
        assertUsage(rows[3])
        privacy(this, episode, rows)
    }
}
