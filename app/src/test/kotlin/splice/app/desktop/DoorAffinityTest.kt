package splice.app.desktop

import io.ktor.client.HttpClient
import io.ktor.client.request.get
import io.ktor.client.request.header
import io.ktor.client.request.post
import io.ktor.client.request.setBody
import io.ktor.client.statement.HttpResponse
import io.ktor.client.statement.bodyAsText
import io.ktor.http.ContentType
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpStatusCode
import io.ktor.http.contentType
import io.ktor.server.routing.get
import io.ktor.server.routing.post
import io.ktor.server.routing.routing
import io.ktor.server.testing.testApplication
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.addJsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonArray
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import splice.core.client.AGENT_HEADER
import splice.core.client.PARENT_AGENT_HEADER
import splice.core.client.SESSION_HEADER
import splice.core.config.UserHome
import splice.core.model.ModelEntry
import java.nio.file.Path

private const val GPT = "claude-codex--gpt-6.2-sol"
private const val GROK = "claude-grok--grok-4.7"
private const val GEMINI = "claude-antigravity--gem-4-carbon"
private const val SONNET = "claude-sonnet-5"
private const val MESSAGES = "/door/v1/messages"

internal class DoorAffinityTest {
    @TempDir
    lateinit var folder: Path

    private val served = mutableListOf<Pair<String, String>>()
    private val parent = "codex" to "gpt-6.2-sol"
    private val other = "grok" to "grok-4.7"

    private fun provider(key: String, id: String) = DoorHttpFixture.recordingProvider(
        key,
        id,
        listOf(ModelEntry(id, id, contextWindow = 200_000)),
        recorded = served,
    )

    private fun exercise(test: suspend Requests.() -> Unit) = UserHome.within(folder.resolve("home")) {
        testApplication {
            val rig = DoorHttpFixture.doorRig(
                folder.resolve("state"),
                listOf(provider("grok", other.second), provider("codex", parent.second), provider("claude", SONNET)),
                listOf(provider("antigravity", "gemini-4-carbon")),
            )
            routing {
                post(MESSAGES) { rig.door.messages(call) }
                post("$MESSAGES/count_tokens") { rig.door.countTokens(call) }
                get("/door/v1/models") { rig.door.models(call) }
            }
            Requests(client, rig).test()
        }
    }

    private inner class Requests(private val http: HttpClient, val rig: DoorHttpFixture.Rig) {
        suspend fun send(
            model: String,
            token: String = rig.token,
            count: Boolean = false,
            max: Int = 64,
            agent: String? = null,
            system: String? = null,
            session: String? = "shared-session",
            metadata: String? = null,
            words: String = "Write a short reply",
            expected: HttpStatusCode = HttpStatusCode.OK,
        ) {
            val response = http.post(if (count) "$MESSAGES/count_tokens" else MESSAGES) {
                header(HttpHeaders.Authorization, "Bearer $token")
                if (session != null) header(SESSION_HEADER, session)
                if (agent != null) header(agent, "worker-9")
                contentType(ContentType.Application.Json)
                setBody(
                    buildJsonObject {
                        put("model", model)
                        if (metadata != null) {
                            val ids = buildJsonObject { put("session_id", metadata) }
                            put("metadata", buildJsonObject { put("user_id", ids.toString()) })
                        }
                        if (!count) put("max_tokens", max)
                        if (system != null) put("system", system)
                        putJsonArray("messages") {
                            addJsonObject { put("role", "user"); put("content", words) }
                        }
                    }.toString(),
                )
            }
            val body = response.bodyAsText()
            assertEquals(expected, response.status, body)
            if (count && expected == HttpStatusCode.OK) {
                assertEquals("17", Json.parseToJsonElement(body).jsonObject["input_tokens"].toString())
            }
        }

        suspend fun models(token: String): HttpResponse = http.get("/door/v1/models") {
            header(HttpHeaders.Authorization, "Bearer $token")
            header(SESSION_HEADER, "shared-session")
        }

        suspend fun listing(token: String): Set<String> {
            val response = models(token)
            assertEquals(HttpStatusCode.OK, response.status)
            return Json.parseToJsonElement(response.bodyAsText()).jsonObject.getValue("data").jsonArray
                .map { it.jsonObject.getValue("id").jsonPrimitive.content }.toSet()
        }

        suspend fun around(side: Pair<String, String> = other, call: suspend () -> Unit) {
            send(GPT)
            call()
            send("haiku")
            assertEquals(listOf(parent, side, parent), served)
        }
    }

    @Test
    fun `conflicting session claims cannot change either conversation`() = exercise {
        send(GPT)
        send(SONNET, session = "sibling")
        send(GROK, metadata = "sibling")
        send("haiku")
        send("haiku", session = "sibling")
        val sibling = "claude" to SONNET
        assertEquals(listOf(parent, sibling, other, parent, sibling), served)
    }

    @Test
    fun `a metadata only switch is remembered for the same session`() = exercise {
        send(GROK)
        send(GPT, session = null, metadata = "shared-session")
        send("haiku")
        assertEquals(listOf(other, parent, parent), served)
    }

    @Test
    fun `counting another selector cannot move the parent`() = exercise {
        around { send(GROK, count = true) }
    }

    @Test
    fun `checking a model before a switch cannot commit it`() = exercise {
        around { send(GROK, max = 1) }
    }

    @Test
    fun `suggesting the next user message cannot switch provider`() = exercise {
        around { send(GROK, words = "[SUGGESTION MODE: Suggest the next thing the user might type.]") }
    }

    @Test
    fun `a child using an explicit selector cannot move the parent`() = exercise {
        around { send(GROK, agent = AGENT_HEADER) }
    }

    @Test
    fun `a child naming a served Claude model cannot move the parent`() = exercise {
        around("claude" to SONNET) { send(SONNET, agent = AGENT_HEADER) }
    }

    @Test
    fun `a nested request identified by its parent cannot move the main thread`() = exercise {
        around { send(GROK, agent = PARENT_AGENT_HEADER) }
    }

    @Test
    fun `an explicit auto review selector is local to the review`() = exercise {
        around { send(GROK, system = REVIEW_OPENING) }
    }

    @Test
    fun `ordinary toolless parent switches still change the following tier`() = exercise {
        send(GPT)
        send("haiku")
        send(GROK)
        send("haiku")
        send(SONNET)
        send("haiku")
        assertEquals(listOf(parent, parent, other, other, "claude" to SONNET, "claude" to SONNET), served)
    }

    @Test
    fun `Desktop and terminal choose independently with the same session header`() = exercise {
        send(GPT)
        send(GROK, rig.desktop)
        send("haiku")
        send("haiku", rig.desktop)
        send(SONNET)
        send("haiku", rig.desktop)
        assertEquals(listOf(parent, other, parent, other, "claude" to SONNET, other), served)
    }

    @Test
    fun `discovery and rejected keys cannot grant access or change the selected provider`() = exercise {
        send(GPT)
        assertTrue(GEMINI in listing(rig.desktop))
        val terminal = listing(rig.token)
        assertTrue(SONNET in terminal)
        assertFalse(GEMINI in terminal)
        assertEquals(HttpStatusCode.BadRequest, models("invalid").status)
        send(GROK, "invalid", expected = HttpStatusCode.BadRequest)
        send(GEMINI, expected = HttpStatusCode.BadRequest)
        send(GEMINI, count = true, expected = HttpStatusCode.BadRequest)
        send("haiku")
        assertEquals(listOf(parent, parent), served)
    }
}
