package splice.app.gym

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.ValueSource
import splice.app.gym.protocol.EvidenceEofVerdict
import splice.app.gym.protocol.GymEvidenceValidator
import splice.control.mcp.FakeMcpServer
import splice.core.client.LAUNCH_OWNER_HEADER
import splice.core.client.LocalLaunchHeaders
import splice.core.client.SESSION_HEADER
import splice.core.turn.GYM_TOOL_POLICY_DIGEST
import splice.core.turn.GymHeaders
import splice.core.util.JsonScalars
import java.net.http.HttpRequest
import java.net.http.HttpResponse
import java.nio.file.Files
import java.nio.file.Path

private const val REFUSE = "refuse"
private const val RECOVER = "return_tool_error"
private const val ALLOWED = "safe_lookup"
private const val BLOCKED = "private_action"
private const val CALL_ID = "call-sentinel"
private const val TRANSPORT = "Mcp-Session-Id"
private const val LIST = """{"jsonrpc":"2.0","id":2,"method":"tools/list"}"""
private const val INIT = """{"jsonrpc":"2.0","id":1,"method":"initialize",""" +
    """"params":{"protocolVersion":"2025-06-18","capabilities":{},"clientInfo":{"name":"t","version":"1"}}}"""

class AppToolSurfaceIntegrationTest {
    @ParameterizedTest
    @ValueSource(strings = [REFUSE, RECOVER])
    fun `door gates tools before and after translation independently of observation`(
        mode: String,
        @TempDir home: Path,
    ) = GymServer(home).run {
        val episode = GymClient(this, GYM_MESSAGES)
        val receipt = enrollPolicy(this, episode, mode)
        val env = launch()
        fun door(): HttpRequest.Builder {
            val builder = request("/door/v1/messages", env.text("ANTHROPIC_AUTH_TOKEN"))
            env.text("ANTHROPIC_CUSTOM_HEADERS").lines().forEach {
                builder.header(it.substringBefore(':'), it.substringAfter(':').trim())
            }
            return builder.header(SESSION_HEADER, episode.session)
        }
        val metadata = """{"user_id":"{\"session_id\":\"${episode.session}\"}"}"""
        val model = env.text("ANTHROPIC_MODEL")
        val body = """{"model":"$model","max_tokens":128,"metadata":$metadata,""" +
            """"messages":[{"role":"user","content":"prompt-sentinel"}],"tools":${tools(false)}}"""
        val choice = """{"type":"tool","name":"$BLOCKED"}"""
        val corrupt = episode.correlate(door()).setHeader(GymHeaders.PROOF, "bad")
        withoutProof(this, listOf(door(), corrupt), body, choice)
        toolNext.set(true)
        val answer = send(episode.correlate(door()), body, if (mode == REFUSE) 400 else 200)
        assertFalse(CALL_ID in answer || "\"tool_use\"" in answer, answer)
        if (mode == REFUSE) {
            assertTrue("invalid_request_error" in answer && "disallowed" in answer, answer)
        } else {
            assertTrue("answer-sentinel" in answer, answer)
            assertTrue("disallowed" in wires.last() && CALL_ID in wires.last())
        }
        verifyTurn(this, episode, receipt, mode)
    }

    @ParameterizedTest
    @ValueSource(strings = [REFUSE, RECOVER])
    fun `native chat gates tools with only the launch binding and observes only proven turns`(
        mode: String,
        @TempDir home: Path,
    ) = GymServer(home).run {
        val episode = GymClient(this)
        val receipt = enrollPolicy(this, episode, mode)
        val plain = request(CHAT_PATH, key, listen)
            .header(LocalLaunchHeaders.GYM_SESSION, episode.session)
            .header(LAUNCH_OWNER_HEADER, episode.owner)
        val corrupt = episode.native().setHeader(GymHeaders.PROOF, "bad")
        val body = CHAT_BODY.dropLast(1) + ""","tools":${tools(true)}}"""
        val choice = """{"type":"function","function":{"name":"$BLOCKED"}}"""
        withoutProof(this, listOf(plain, corrupt), body, choice)
        toolNext.set(true)
        val answer = send(episode.native(), body, if (mode == REFUSE) 403 else 200)
        assertFalse(CALL_ID in answer || "tool_calls" in answer, answer)
        assertTrue("disallowed" in answer, answer)
        if (mode == RECOVER) assertTrue("[tool_policy_error]" in answer && "stop" in answer, answer)
        verifyTurn(this, episode, receipt, mode)
    }

    @Test
    fun `unbound chat leaves declarations and the closed v1 record shapes alone`(@TempDir home: Path) =
        GymServer(home).run {
            val episode = GymClient(this)
            assertFalse(GYM_TOOL_POLICY_DIGEST in episode.enroll())
            toolNext.set(true)
            val answer = send(episode.native(), CHAT_BODY.dropLast(1) + ""","tools":${tools(true)}}""")
            assertTrue(CALL_ID in answer && BLOCKED in wires.last())
            // GymDecoder rejects any extra field, including a null policy field.
            val rows = episode.close()
            assertEquals(listOf("request", "upstream", "turn_complete", "terminal"), rows.map { it.text("kind") })
        }

    @ParameterizedTest
    @ValueSource(strings = [GYM_MESSAGES, NATIVE])
    fun `MCP filters a shared child by launch not transport and records only actual denials`(
        ingress: String,
        @TempDir home: Path,
    ) {
        val global = """{"mcpServers":{"fake":${FakeMcpServer.entry()}}}"""
        Files.writeString(home.resolve(".claude.json"), global)
        GymServer(Files.createDirectory(home.resolve("daemon"))).run {
            val episode = GymClient(this, ingress)
            val receipt = enrollPolicy(this, episode, REFUSE)
            val init = request("/mcp/fake").POST(HttpRequest.BodyPublishers.ofString(INIT)).build()
            val reply = client.send(init, HttpResponse.BodyHandlers.ofString())
            assertEquals(200, reply.statusCode(), reply.body())
            val transport = reply.headers().firstValue(TRANSPORT).orElseThrow()
            fun bound(path: String): HttpRequest.Builder {
                val post = request(path).header(TRANSPORT, transport)
                return if (ingress == GYM_MESSAGES) {
                    post.header(SESSION_HEADER, episode.session)
                } else {
                    post.header(LocalLaunchHeaders.GYM_SESSION, episode.session)
                        .header(LAUNCH_OWNER_HEADER, episode.owner)
                }
            }
            for (path in listOf("/mcp/fake", "/mcp/compact/fake")) {
                assertTrue(listed(send(bound(path), LIST)).isEmpty())
                assertEquals(listOf("echo"), listed(send(request(path).header(TRANSPORT, transport), LIST)))
                refused(send(bound(path), call("echo")))
            }
            for (wrapper in listOf("call_tool", "describe_tool")) {
                refused(send(bound("/mcp/compact/fake"), call(wrapper)))
            }
            val rows = evidence(this, episode, receipt)
            assertEquals("0", rows.last().text("request_count"))
            assertEquals("3", rows.last().text(DISALLOWED_CALLS))
            assertEquals(listOf("1", "2", "3"), rows.dropLast(1).map { it.text(DISALLOWED_CALLS) })
            assertTrue(rows.dropLast(1).all { it.text("kind") == DISALLOWED_EVENT && it.text("source") == "mcp" })
            assertFalse("echo" in rows.toString())
            refused(send(bound("/mcp/fake"), call("echo")))
        }
    }

    private fun call(name: String): String =
        """{"jsonrpc":"2.0","id":3,"method":"tools/call","params":{"name":"$name","arguments":{"tool":"echo"}}}"""

    private fun listed(body: String): List<String> =
        obj(body).getValue("result").jsonObject.getValue("tools").jsonArray.map { it.jsonObject.text("name") }

    private fun refused(body: String) {
        assertEquals("-32003", obj(body).getValue("error").jsonObject.text("code"), body)
    }

    private fun tools(chat: Boolean): String = listOf(ALLOWED, BLOCKED).joinToString(",", "[", "]") { name ->
        if (chat) {
            """{"type":"function","function":{"name":"$name","parameters":{"type":"object"}}}"""
        } else {
            """{"name":"$name","input_schema":{"type":"object"}}"""
        }
    }

    private fun enrollPolicy(server: GymServer, episode: GymClient, mode: String): JsonObject {
        val policy = """{"allow_tools":["$ALLOWED"],"disallowed_call_mode":"$mode"}"""
        val receipt = server.enroll(episode.form.dropLast(1) + ""","tool_policy":$policy}""")
        assertEquals("true", receipt.text("supported"))
        episode.proof = receipt.text("proof")
        return receipt
    }

    private fun withoutProof(server: GymServer, requests: List<HttpRequest.Builder>, body: String, choice: String) {
        for (builder in requests) {
            assertTrue("answer-sentinel" in server.send(builder, body))
            assertTrue(ALLOWED in server.wires.last() && BLOCKED !in server.wires.last())
            val forced = body.dropLast(1) + ""","tool_choice":$choice}"""
            assertTrue("tool_choice" in server.send(builder, forced, 400))
        }
    }

    private fun verifyTurn(server: GymServer, episode: GymClient, receipt: JsonObject, mode: String) {
        val rows = evidence(server, episode, receipt)
        val event = rows.single { it.text("kind") == DISALLOWED_EVENT }
        assertEquals(mode, event.text(ENFORCEMENT_MODE))
        for (kind in listOf("request", "turn_complete")) {
            val row = rows.single { it.text("kind") == kind }
            assertEquals("2", row.text(DECLARED_TOOLS))
            assertEquals("1", row.text(FILTERED_TOOLS))
            assertEquals(event.text("turn_id"), row.text("turn_id"))
        }
        assertEquals("1", rows.last().text("request_count"))
        assertEquals("1", rows.last().text(DISALLOWED_CALLS))
        assertEquals("1", rows.single { it.text("kind") == "turn_complete" }.text(DISALLOWED_CALLS))
    }

    private fun evidence(server: GymServer, episode: GymClient, receipt: JsonObject): List<JsonObject> {
        server.send(server.request("${episode.path}/close"), "")
        val stream = server.send(server.request("${episode.path}/stream"))
        val secrets = listOf(ALLOWED, BLOCKED, "-sentinel", episode.session, episode.owner, episode.proof)
        assertFalse(secrets.any { it in stream })
        val digest = receipt.text(GYM_TOOL_POLICY_DIGEST)
        val validator = GymEvidenceValidator(
            episode.run,
            episode.id,
            receipt.text("producer_epoch"),
            toolPolicyDigest = digest,
        )
        assertTrue(stream.endsWith("\n"))
        val rows = stream.removeSuffix("\n").lines().onEach { validator.accept(it) }.map(::obj)
        assertEquals(EvidenceEofVerdict.Complete, validator.finishAtEof(), rows.toString())
        assertEquals(digest, rows.last().text(GYM_TOOL_POLICY_DIGEST))
        return rows
    }

    private fun obj(text: String): JsonObject = checkNotNull(JsonScalars.strictObjectOrNull(Json, text))
}
