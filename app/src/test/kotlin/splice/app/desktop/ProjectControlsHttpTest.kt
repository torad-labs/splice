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
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Test
import splice.app.provider.ServingProviders
import splice.core.config.UserHome
import splice.core.util.WallClock
import splice.desktop.steer.ProjectAddress
import splice.desktop.steer.ProjectControl
import splice.desktop.steer.ProjectHook
import splice.desktop.steer.ProjectMessage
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
    private val child = address().copy(session = "desktop-chat")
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
        return request.copy(signature = signature(fields))
    }

    private fun signature(fields: List<String>): String {
        val signer = Signature.getInstance("Ed25519")
        signer.initSign(keys.private)
        signer.update(Json.encodeToString(fields).encodeToByteArray())
        return Base64.getEncoder().encodeToString(signer.sign())
    }

    private fun withDesktop(
        owned: Boolean = true,
        desktopOnly: ServingProviders = ServingProviders { emptyList() },
        run: suspend Calls.() -> Unit,
    ) = UserHome.within(tempDir) {
        testApplication {
            record(main)
            record(child)
            record(cowork)
            val origin = ProjectOrigin { call, file, id ->
                val sibling = call.request.headers["X-Test-Sibling"] != null
                ProcessHandle.current().takeIf { owned && !sibling && Files.readString(file).contains(id) }
            }
            val daemon = steerRig(
                state,
                keys,
                xdg,
                clock = WallClock { now },
                projectOrigin = origin,
                gatewayOwns = { it == gatewaySession },
                desktopOnly = desktopOnly,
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

        suspend fun send(
            id: String,
            chat: ProjectAddress = child,
            priority: String = "now",
        ): HttpResponse = http.post("/api/desktop/steer") {
            val words = "  signed input  "
            val key = listOf(chat.target, id, words)
            val fields = listOf("splice-cowork/v2", chat.target, chat.session, id, words, priority)
            header(HttpHeaders.Authorization, "Bearer ${rig.mgmtToken}")
            contentType(ContentType.Application.Json)
            setBody(
                buildJsonObject {
                    put("id", id)
                    put("text", words)
                    put("target", chat.target)
                    put("session", chat.session)
                    put("priority", priority)
                    put("signature", signature(listOf("splice-cowork/v1") + key))
                    put("gatewaySignature", signature(fields))
                }.toString(),
            )
        }

        suspend fun legacy(id: String, chat: ProjectAddress, words: String) = http.post("/api/desktop/steer") {
            header(HttpHeaders.Authorization, "Bearer ${rig.mgmtToken}")
            contentType(ContentType.Application.Json)
            setBody(
                buildJsonObject {
                    put("target", chat.target)
                    put("id", id)
                    put("text", words)
                    put("signature", signature(listOf("splice-cowork/v1", chat.target, id, words)))
                }.toString(),
            )
        }

        suspend fun delivery(id: String) = http.get("/api/desktop/steer/$id") {
            header(HttpHeaders.Authorization, "Bearer ${rig.mgmtToken}")
        }.json().str("delivery")

        suspend fun inbox(id: String, words: String = "  signed input  ") = http.post("/api/desktop/project-inbox") {
            val fields = listOf("splice-project/v1", "send", child.space, child.target, child.session, id, words)
            val item = ProjectMessage("send", child.space, child.target, child.session, id, words, signature(fields))
            header(HttpHeaders.Authorization, "Bearer ${rig.mgmtToken}")
            contentType(ContentType.Application.Json)
            setBody(Json.encodeToString(item))
        }

        suspend fun receipt(ticket: String, result: String = "entered") = http.post("/hooks/steer/receipt") {
            header(HttpHeaders.Authorization, "Bearer ${rig.turnToken}")
            contentType(ContentType.Application.Json)
            setBody("""{"id":"$ticket","status":"$result"}""")
        }

        suspend fun poll(turn: String, chat: ProjectAddress = child, sibling: Boolean = false) =
            http.get("/hooks/steer/next?controls=1&session=${chat.session}&turn=$turn&timeout_ms=5000") {
                if (sibling) header("X-Test-Sibling", "yes")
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
    fun `a legacy Cowork handoff retains the exact signed indentation and line endings`() = withDesktop {
        coroutineScope {
            val poll = async { poll("working", cowork) }
            rig.steer.awaitWaiting(cowork.session, poll)
            val words = "  first line\r\n\tsecond line\n"
            assertEquals("handed", legacy("exact", cowork, words).json().str("delivery"))
            val received = poll.await().json()
            assertEquals(words, received.str("text"))
            assertEquals(HttpStatusCode.OK, receipt(received.str("id")).status)
        }
    }

    @Test
    fun `a changed signed v1 payload cannot inherit a prior entry after restart`() {
        withDesktop {
            coroutineScope {
                val first = async { poll("working", cowork) }
                rig.steer.awaitWaiting(cowork.session, first)
                assertEquals("handed", legacy("format", cowork, "run").json().str("delivery"))
                assertEquals(HttpStatusCode.OK, receipt(first.await().json().str("id")).status)
            }
        }
        withDesktop {
            assertEquals("entered", legacy("format", cowork, "run").json().str("delivery"))
            assertEquals(HttpStatusCode.Conflict, legacy("format", cowork, "  run\n").status)
        }
    }

    @Test
    fun `a v1 retry cannot take a second poll while a prior v2 ticket remains unknown`() {
        var ticket = ""
        withDesktop {
            coroutineScope {
                val first = async { poll("working", cowork) }
                rig.steer.awaitWaiting(cowork.session, first)
                assertEquals("handed", send("mixed", cowork, "next").json().str("delivery"))
                ticket = first.await().json().str("id")
                assertEquals(HttpStatusCode.OK, receipt(ticket, "unknown").status)
            }
        }
        withDesktop {
            coroutineScope {
                val next = async { poll("next", cowork) }
                rig.steer.awaitWaiting(cowork.session, next)
                val retry = legacy("mixed", cowork, "  signed input  ")
                if (retry.status != HttpStatusCode.Conflict) assertEquals("unknown", retry.json().str("delivery"))
                assertEquals("unknown", delivery("mixed"))
                assertEquals(HttpStatusCode.OK, receipt(ticket).status)
                assertEquals("entered", delivery("mixed"))
                assertEquals("handed", send("fresh", cowork, "next").json().str("delivery"))
                assertEquals(HttpStatusCode.OK, receipt(next.await().json().str("id")).status)
                assertEquals("entered", delivery("fresh"))
            }
        }
    }

    @Test
    fun `only a registered CLI gets v2 text and only its attempt can settle the public ID`() {
        var ticket = ""
        withDesktop {
            coroutineScope {
                val genuine = async { poll("genuine") }
                rig.steer.awaitWaiting(child.session, genuine)
                assertEquals(HttpStatusCode.NoContent, poll("sibling", sibling = true).status)
                assertEquals("genuine", status(child).str("turn"))
                assertEquals("handed", send("phone").json().str("delivery"))
                val envelope = genuine.await().json()
                assertEquals("  signed input  ", envelope.str("text"))
                ticket = envelope.str("id")
                assertEquals(HttpStatusCode.NotFound, receipt("phone").status)
                assertEquals(HttpStatusCode.NotFound, receipt(ticket + "wrong").status)
                assertEquals("handed", send("phone").json().str("delivery"))
            }
        }
        withDesktop {
            assertEquals(HttpStatusCode.OK, receipt(ticket).status)
            assertEquals("entered", send("phone").json().str("delivery"))
        }
    }

    @Test
    fun `a rebound chat cannot inherit entry for the old CLI but can receive the same words under a new ID`() {
        withDesktop {
            coroutineScope {
                val first = async { poll("original") }
                rig.steer.awaitWaiting(child.session, first)
                assertEquals("handed", send("original-id", priority = "next").json().str("delivery"))
                assertEquals(HttpStatusCode.OK, receipt(first.await().json().str("id")).status)
                assertEquals("entered", delivery("original-id"))
            }
        }
        withDesktop {
            val rebound = child.copy(session = UUID.randomUUID().toString())
            record(rebound)
            coroutineScope {
                val next = async { poll("successor", rebound) }
                rig.steer.awaitWaiting(rebound.session, next)
                assertEquals(HttpStatusCode.Conflict, send("original-id", rebound).status)
                assertEquals("entered", delivery("original-id"))
                assertEquals("successor", status(rebound).str("turn"))
                assertEquals("handed", send("new-id", rebound, "next").json().str("delivery"))
                val accepted = next.await().json()
                assertEquals("  signed input  ", accepted.str("text"))
                assertEquals(HttpStatusCode.OK, receipt(accepted.str("id")).status)
                assertEquals("entered", delivery("new-id"))
            }
        }
    }

    @Test
    fun `a taken Project message cannot also take a signed steering poll after restart`() {
        withDesktop {
            assertEquals("queued", inbox("project-first").json().str("delivery"))
            val ticket = poll("original").json().str("id")
            assertEquals(HttpStatusCode.OK, receipt(ticket, "unknown").status)
        }
        withDesktop {
            coroutineScope {
                val next = async { poll("successor") }
                rig.steer.awaitWaiting(child.session, next)
                val replay = send("project-first")
                if (replay.status != HttpStatusCode.Conflict) assertEquals("unknown", replay.json().str("delivery"))
                assertEquals("successor", status(child).str("turn"))
                assertEquals("handed", send("independent", priority = "next").json().str("delivery"))
                assertEquals(HttpStatusCode.OK, receipt(next.await().json().str("id")).status)
                assertEquals("entered", delivery("independent"))
                assertEquals("unknown", inbox("project-first").json().str("delivery"))
            }
        }
    }

    @Test
    fun `a signed native handoff excludes a competing Project claim even before receipt`() = withDesktop {
        coroutineScope {
            val first = async { poll("original") }
            rig.steer.awaitWaiting(child.session, first)
            assertEquals("handed", send("steer-first", priority = "next").json().str("delivery"))
            val ticket = first.await().json().str("id")
            assertEquals(HttpStatusCode.Conflict, inbox("steer-first", "changed words").status)
            val replay = inbox("steer-first")
            if (replay.status != HttpStatusCode.Conflict) assertEquals("handed", replay.json().str("delivery"))
            assertEquals(HttpStatusCode.OK, receipt(ticket).status)
            assertEquals("entered", delivery("steer-first"))
            assertEquals("queued", inbox("new-project-id").json().str("delivery"))
            val other = poll("successor").json().str("id")
            assertEquals(HttpStatusCode.OK, receipt(other).status)
            assertEquals("entered", inbox("new-project-id").json().str("delivery"))
        }
    }

    @Test
    fun `a lost Cowork Stop reply and late receipt cannot abort or settle the next turn`() = withDesktop {
        coroutineScope {
            val old = async { poll("old", cowork) }
            rig.steer.awaitWaiting(cowork.session, old)
            assertEquals("handed", send("old-id", cowork, "next").json().str("delivery"))
            val ticket = old.await().json().str("id")
            val busy = async { poll("old", cowork) }
            rig.steer.awaitWaiting(cowork.session, busy)
            val stop = signed(ProjectControl("stop", cowork, id = "cut-old", turn = "old"))
            control(stop)
            assertEquals("old", busy.await().json().str("stopTurn"))
            assertEquals("stopping", control(stop).json().str("status"))
            hook(cowork, "old", "abort")
            assertEquals(HttpStatusCode.OK, receipt(ticket, "unknown").status)
            val next = async { poll("new", cowork) }
            rig.steer.awaitWaiting(cowork.session, next)
            assertEquals("stopped", control(stop).json().str("status"))
            assertEquals("unknown", send("old-id", cowork).json().str("delivery"))
            assertEquals("new", status(cowork).str("turn"))
            assertEquals("handed", send("new-id", cowork, "next").json().str("delivery"))
            val current = next.await().json()
            assertFalse("stopTurn" in current)
            assertEquals(HttpStatusCode.OK, receipt(ticket).status)
            assertEquals("entered", delivery("old-id"))
            assertEquals("handed", delivery("new-id"))
            assertEquals(HttpStatusCode.OK, receipt(current.str("id")).status)
            assertEquals("entered", delivery("new-id"))
        }
    }

    @Test
    fun `a sibling alone cannot claim a signed v2 delivery`() = withDesktop {
        coroutineScope {
            val sibling = async { poll("other", sibling = true) }
            rig.steer.awaitWaiting(child.session, sibling)
            assertEquals("not_active", send("pending").json().str("delivery"))
            val genuine = async { poll("ours") }
            assertEquals(HttpStatusCode.NoContent, sibling.await().status)
            assertEquals("handed", send("pending").json().str("delivery"))
            assertEquals("  signed input  ", genuine.await().json().str("text"))
        }
    }

    @Test
    fun `competing Gemini prompts block native Stop and signed fallback including after restart`() {
        val stop = signed(ProjectControl("stop", child, id = "pending", turn = "busy"))
        withDesktop {
            coroutineScope {
                val native = async { poll("busy") }
                rig.steer.awaitWaiting(child.session, native)
                assertEquals("stopping", control(stop).json().str("status"))
                assertEquals("""{"stopTurn":"busy"}""", native.await().bodyAsText())
            }
        }
        val exercise = object : GeminiTransportFixture() {
            fun compete() = chat { desktop, agy ->
                val first = desktop.send(listOf("first seed"))
                assertEquals(listOf("first seed"), agy.given(0))
                val folder = tempDir.resolve("agent-0")
                Files.move(folder.resolve("prompt.0"), folder.resolve("first-prompt"))
                val second = desktop.send(listOf("second seed"))
                assertEquals(listOf("second seed"), agy.given(0))
                verifyAmbiguity(desktop.gemini)
                agy.says(0, 0, "Done")
                agy.ends(0, 1)
                assertEquals("Done", first.rest())
                assertEquals("Done", second.rest())
            }
        }
        exercise.tempDir = Files.createDirectories(tempDir.resolve("competition"))
        exercise.compete()
    }

    private fun verifyAmbiguity(providers: ServingProviders) = withDesktop(desktopOnly = providers) {
        coroutineScope {
            val poll = async { poll("busy") }
            rig.steer.awaitWaiting(child.session, poll)
            assertFalse("turn" in status(child))
            val result = send("new")
            assertEquals(HttpStatusCode.Conflict, result.status)
            assertEquals("ambiguous", Json.parseToJsonElement(result.bodyAsText()).jsonObject.str("status"))
            // A bridge rolling back to its v1 envelope must not bypass the competing owners.
            val fallback = legacy("new", child, "  signed input  ")
            assertEquals(HttpStatusCode.Conflict, fallback.status)
            assertEquals("ambiguous", Json.parseToJsonElement(fallback.bodyAsText()).jsonObject.str("status"))
            rig.steer.markIdle(child.session, "busy")
            assertEquals(HttpStatusCode.NoContent, poll.await().status)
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
