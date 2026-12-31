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
import splice.core.config.UserHome
import splice.core.util.WallClock
import splice.desktop.steer.ProjectAddress
import splice.desktop.steer.ProjectControl
import splice.desktop.steer.ProjectHook
import splice.desktop.steer.ProjectOrigin
import java.nio.file.Files
import java.security.KeyPairGenerator
import java.security.Signature
import java.util.Base64
import java.util.UUID

private const val CONTROLS_API = "/api/desktop/project-control"
private const val CONTROL_CHAT_PREFIX = 8

internal class ProjectControlsHttpTest : DesktopSteerHttpFixture() {
    private var now = 0L
    private var gatewaySession: String? = null
    private val state get() = tempDir.resolve("state")
    private val xdg get() = tempDir.resolve("xdg")
    private val keys = KeyPairGenerator.getInstance("Ed25519").generateKeyPair()
    private val main = address()
    private val child = address()
    private val cowork = address().copy(space = "")

    private fun address() = ProjectAddress("project", "local_${UUID.randomUUID()}", UUID.randomUUID().toString())

    private fun record(chat: ProjectAddress) {
        val folder = Files.createDirectories(xdg.resolve("Claude-3p/local-agent-mode-sessions/test/account"))
        Files.writeString(folder.resolve("spaces.json"), """{"spaces":[{"id":"project"}]}""")
        val id = chat.target.removePrefix("local_").take(CONTROL_CHAT_PREFIX)
        Files.createDirectories(folder.resolve(id).resolve("host-cwd"))
        val parent = when (chat) {
            main -> ""","spaceId":"project","sessionType":"main_chat""""
            cowork -> ""
            else -> ""","spaceId":"project","mainChatSessionId":"${main.target}""""
        }
        Files.writeString(
            folder.resolve("${chat.target}.json"),
            """{"sessionId":"${chat.target}","cliSessionId":"${chat.session}","hostLoopMode":true$parent}""",
        )
    }

    private fun signed(request: ProjectControl): ProjectControl {
        val fields = with(request) {
            listOf(
                "splice-project-control/v1", action, chat.space, chat.target, chat.session, id,
                turn.orEmpty(), version.toString(), "", "",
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
            record(cowork)
            val origin = ProjectOrigin { _, file, id ->
                ProcessHandle.current().takeIf { owned && Files.readString(file).contains(id) }
            }
            val daemon = steerRig(
                state,
                keys,
                xdg,
                clock = WallClock { now },
                projectOrigin = origin,
                gatewayOwns = { it == gatewaySession },
            )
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

        suspend fun hook(chat: ProjectAddress, turn: String, event: String) =
            http.post("/hooks/steer/project") {
                header(HttpHeaders.Authorization, "Bearer ${rig.turnToken}")
                contentType(ContentType.Application.Json)
                setBody(Json.encodeToString(ProjectHook(chat.session, turn, event)))
            }

        suspend fun poll(turn: String, chat: ProjectAddress = child) =
            http.get("/hooks/steer/next?controls=1&session=${chat.session}&turn=$turn&timeout_ms=5000") {
                header(HttpHeaders.Authorization, "Bearer ${rig.turnToken}")
            }
    }

    @Test
    fun `Stop goes only to the named turn and is not confirmed until its abort`() = withDesktop {
        coroutineScope {
            val current = async { poll("one") }
            rig.steer.awaitWaiting(child.session, current)
            val stop = signed(ProjectControl("stop", child, id = "cut", turn = "one"))
            assertEquals("one", status(child).str("turn"))
            assertEquals(HttpStatusCode.Unauthorized, control(stop, rig.turnToken).status)
            assertEquals(HttpStatusCode.Forbidden, control(stop.copy(chat = main)).status)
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
    fun `Cowork Stop binds the full local and CLI ids and survives a gateway restart`() {
        val stop = signed(ProjectControl("stop", cowork, id = "cowork", turn = "work"))
        withDesktop {
            assertEquals("not_listening", control(stop).json().str("status"))
            assertEquals(HttpStatusCode.NotFound, control(signed(stop.copy(chat = child.copy(space = "")))).status)
            coroutineScope {
                val waiter = async { poll("work", cowork) }
                rig.steer.awaitWaiting(cowork.session, waiter)
                assertEquals("work", status(cowork).str("turn"))
                assertEquals("stopping", control(stop).json().str("status"))
                assertEquals("""{"stopTurn":"work"}""", waiter.await().bodyAsText())
            }
        }
        withDesktop {
            assertEquals("stopping", control(stop).json().str("status"))
            hook(cowork, "work", "abort")
            assertEquals("stopped", control(stop).json().str("status"))
            assertFalse(status(cowork).containsKey("turn"))
        }
    }

    @Test
    fun `two presses share one abort and both survive later turns and restart`() {
        val first = signed(ProjectControl("stop", child, id = "first", turn = "one"))
        val second = signed(first.copy(id = "second"))
        withDesktop {
            coroutineScope {
                val pollOne = async { poll("one") }
                rig.steer.awaitWaiting(child.session, pollOne)
                assertEquals("stopping", control(first).json().str("status"))
                assertEquals("""{"stopTurn":"one"}""", pollOne.await().bodyAsText())
                assertEquals("stopping", control(second).json().str("status"))
                hook(child, "one", "abort")
                val pollTwo = async { poll("two") }
                rig.steer.awaitWaiting(child.session, pollTwo)
                assertEquals("conflict", control(signed(first.copy(turn = "two"))).json().str("status"))
                val next = signed(first.copy(id = "next", turn = "two"))
                assertEquals("stopping", control(next).json().str("status"))
                assertEquals("""{"stopTurn":"two"}""", pollTwo.await().bodyAsText())
                hook(child, "one", "abort")
                assertEquals("stopping", control(next).json().str("status"))
                hook(child, "two", "finish")
                assertEquals("already_over", control(next).json().str("status"))
            }
        }
        withDesktop {
            assertEquals("stopped", control(first).json().str("status"))
            assertEquals("stopped", control(second).json().str("status"))
        }
    }

    @Test
    fun `native Stop cannot claim a gateway turn or replay a pending abort to it`() = withDesktop {
        coroutineScope {
            val native = async { poll("busy") }
            rig.steer.awaitWaiting(child.session, native)
            val stop = signed(ProjectControl("stop", child, id = "cut", turn = "busy"))
            gatewaySession = child.session
            assertFalse("turn" in status(child))
            assertEquals("not_listening", control(stop).json().str("status"))
            gatewaySession = null
            assertEquals("stopping", control(stop).json().str("status"))
            assertEquals("""{"stopTurn":"busy"}""", native.await().bodyAsText())
            gatewaySession = child.session
            val retry = async { poll("busy") }
            rig.steer.awaitWaiting(child.session, retry)
            assertFalse("turn" in status(child))
            rig.steer.markIdle(child.session, "busy")
            assertEquals(HttpStatusCode.NoContent, retry.await().status)
        }
    }

    @Test
    fun `another CLI cannot offer a turn to stop`() = withDesktop(owned = false) {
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
