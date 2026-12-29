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
import io.ktor.server.routing.routing
import io.ktor.server.testing.testApplication
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Test
import splice.core.client.SESSION_HEADER
import splice.core.config.UserHome
import splice.core.util.WallClock
import splice.desktop.record.DesktopKey
import splice.desktop.steer.ProjectAddress
import splice.desktop.steer.ProjectControl
import splice.desktop.steer.ProjectHook
import splice.desktop.steer.ProjectOrigin
import splice.storage.config.StatePaths
import java.nio.file.Files
import java.security.KeyPairGenerator
import java.security.Signature
import java.util.Base64
import java.util.UUID

private const val CONTROLS_API = "/api/desktop/project-control"
private const val CONTROL_CHAT_PREFIX = 8
private const val PICK = "claude-codex--gpt-6.2-sol"

internal class ProjectControlsHttpTest : DesktopSteerHttpFixture() {
    private var now = 0L
    private val state get() = tempDir.resolve("state")
    private val xdg get() = tempDir.resolve("xdg")
    private val keys = KeyPairGenerator.getInstance("Ed25519").generateKeyPair()
    private val main = address()
    private val child = address()

    private fun address() = ProjectAddress("project", "local_${UUID.randomUUID()}", UUID.randomUUID().toString())

    private fun record(chat: ProjectAddress) {
        val folder = Files.createDirectories(xdg.resolve("Claude-3p/local-agent-mode-sessions/test/account"))
        Files.writeString(folder.resolve("spaces.json"), """{"spaces":[{"id":"project"}]}""")
        val id = chat.target.removePrefix("local_").take(CONTROL_CHAT_PREFIX)
        Files.createDirectories(folder.resolve(id).resolve("host-cwd"))
        val type = if (chat == main) """"sessionType":"main_chat"""" else """"mainChatSessionId":"${main.target}""""
        Files.writeString(
            folder.resolve("${chat.target}.json"),
            """{"sessionId":"${chat.target}","cliSessionId":"${chat.session}","spaceId":"project",""" +
                """"hostLoopMode":true,$type}""",
        )
    }

    private fun signed(request: ProjectControl): ProjectControl {
        val fields = with(request) {
            listOf(
                "splice-project-control/v1", action, chat.space, chat.target, chat.session, id,
                turn.orEmpty(), version.toString(), model.orEmpty(), effort.orEmpty(),
            )
        }
        val signer = Signature.getInstance("Ed25519")
        signer.initSign(keys.private)
        signer.update(Json.encodeToString(fields).encodeToByteArray())
        return request.copy(signature = Base64.getEncoder().encodeToString(signer.sign()))
    }

    private fun withDesktop(owned: Boolean = true, run: suspend Calls.() -> Unit) = UserHome.within(tempDir) {
        testApplication {
            record(main)
            record(child)
            val origin = ProjectOrigin { _, file, id ->
                ProcessHandle.current().takeIf { owned && Files.readString(file).contains(id) }
            }
            val daemon = steerRig(state, keys, xdg, clock = WallClock { now }, projectOrigin = origin)
            routing { daemon.routes.register(this) }
            Calls(client, daemon).run()
        }
    }

    private suspend fun HttpResponse.json(): JsonObject {
        assertEquals(HttpStatusCode.OK, status)
        return Json.parseToJsonElement(bodyAsText()).jsonObject
    }

    private fun JsonObject.str(field: String) = getValue(field).jsonPrimitive.content

    private inner class Calls(val http: HttpClient, val rig: SteerRig) {
        suspend fun control(request: ProjectControl, bearer: String = rig.mgmtToken) = http.post(CONTROLS_API) {
            header(HttpHeaders.Authorization, "Bearer $bearer")
            contentType(ContentType.Application.Json)
            setBody(Json.encodeToString(request))
        }

        suspend fun status(chat: ProjectAddress) = control(ProjectControl("status", chat)).json()

        suspend fun hook(chat: ProjectAddress, turn: String, event: String, query: String = "?controls=1") =
            http.post("/hooks/steer/project$query") {
                header(HttpHeaders.Authorization, "Bearer ${rig.turnToken}")
                contentType(ContentType.Application.Json)
                setBody(Json.encodeToString(ProjectHook(chat.session, turn, event)))
            }

        suspend fun request(chat: ProjectAddress) {
            val key = DesktopKey(StatePaths(baseOverride = state).desktopKeyFile) {}.get()
            val answer = http.post("/door/v1/messages") {
                header(HttpHeaders.Authorization, "Bearer $key")
                header(SESSION_HEADER, chat.session)
                contentType(ContentType.Application.Json)
                setBody(
                    """{"model":"$PICK","max_tokens":200,"output_config":{"effort":"low"},""" +
                        """"tools":[{"name":"ToolSearch"}],"messages":[{"role":"user","content":"a turn"}]}""",
                )
            }
            assertEquals("msg_1", answer.json().str("id"))
        }

        suspend fun poll(turn: String) =
            http.get("/hooks/steer/next?controls=1&session=${child.session}&turn=$turn&timeout_ms=5000") {
                header(HttpHeaders.Authorization, "Bearer ${rig.turnToken}")
            }
    }

    @Test
    fun `the next real request confirms a signed selection only for the addressed chat`() = withDesktop {
        val pick = signed(ProjectControl("set", child, id = "first", model = PICK))
        assertEquals(HttpStatusCode.Unauthorized, control(pick, rig.turnToken).status)
        assertEquals(HttpStatusCode.Forbidden, control(pick.copy(chat = main)).status)
        assertEquals(HttpStatusCode.Forbidden, control(pick.copy(effort = "max")).status)
        assertEquals("unavailable", control(signed(pick.copy(model = "missing"))).json().str("status"))
        assertEquals("saved", control(pick).json().str("status"))
        assertEquals("1", control(pick).json().str("version"))
        assertFalse(status(child).containsKey("observed"))
        assertEquals(HttpStatusCode.NoContent, hook(main, "other", "start").status)
        assertEquals(HttpStatusCode.NoContent, hook(child, "legacy", "start", "").status)
        val selection = hook(child, "new", "start").json()
        assertFalse(selection.containsKey("token"))
        assertEquals(PICK, selection.getValue("selection").jsonObject.str("model"))
        request(main)
        assertFalse(status(child).containsKey("observed"))
        request(child)
        val actual = status(child).getValue("observed").jsonObject
        assertEquals("new", actual.str("turn"))
        assertEquals("gpt-6.2-sol", actual.str("upstream"))
        assertEquals("low", actual.str("effort"))
    }

    @Test
    fun `a delayed picker replay cannot undo a reset even across restart`() {
        val pick = signed(ProjectControl("set", main, id = "a", model = PICK))
        withDesktop { assertEquals("saved", control(pick).json().str("status")) }
        withDesktop {
            assertEquals(PICK, status(main).getValue("selection").jsonObject.str("model"))
            val reset = signed(ProjectControl("reset", main, id = "b", version = 1))
            assertEquals("2", control(reset).json().str("version"))
            assertEquals("changed", control(pick).json().str("status"))
            assertFalse(status(main).containsKey("selection"))
            assertEquals(HttpStatusCode.NoContent, hook(main, "later", "start").status)
        }
    }

    @Test
    fun `Stop goes only to the named turn and is not confirmed until its abort`() = withDesktop {
        coroutineScope {
            val current = async { poll("one") }
            rig.steer.awaitWaiting(child.session, current)
            val stop = signed(ProjectControl("stop", child, id = "cut", turn = "one"))
            assertEquals("one", status(child).str("turn"))
            assertEquals(HttpStatusCode.Forbidden, control(stop.copy(turn = "two")).status)
            assertEquals("stopping", control(stop).json().str("status"))
            assertEquals("""{"stopTurn":"one"}""", current.await().bodyAsText())
            hook(child, "other", "abort")
            assertEquals("stopping", status(child).getValue("stop").jsonObject.str("status"))
            now = 31_000L
            assertEquals("unknown", control(stop).json().str("status"))
            assertEquals("unknown", status(child).getValue("stop").jsonObject.str("status"))
            hook(child, "one", "abort")
            assertEquals("stopped", control(stop).json().str("status"))
            val next = async { poll("two") }
            rig.steer.awaitWaiting(child.session, next)
            val stale = signed(stop.copy(id = "late"))
            assertEquals("already_over", control(signed(stop.copy(id = "old", turn = "previous"))).json().str("status"))
            assertEquals("already_over", control(stale).json().str("status"))
            assertEquals("stopped", control(stop).json().str("status"))
            assertEquals("two", status(child).str("turn"))
            rig.steer.markIdle(child.session, "two")
            assertEquals(HttpStatusCode.NoContent, next.await().status)
        }
    }

    @Test
    fun `another CLI cannot see the model pick or offer a turn to stop`() = withDesktop(owned = false) {
        val pick = signed(ProjectControl("set", child, id = "pick", model = PICK))
        assertEquals("saved", control(pick).json().str("status"))
        assertEquals(HttpStatusCode.NoContent, hook(child, "wrong", "start").status)
        coroutineScope {
            val waiter = async { poll("wrong") }
            rig.steer.awaitWaiting(child.session, waiter)
            assertFalse(status(child).containsKey("turn"))
            val stop = signed(ProjectControl("stop", child, id = "cut", turn = "wrong"))
            assertEquals("not_listening", control(stop).json().str("status"))
            rig.steer.markIdle(child.session, "wrong")
            assertEquals(HttpStatusCode.NoContent, waiter.await().status)
        }
    }
}
