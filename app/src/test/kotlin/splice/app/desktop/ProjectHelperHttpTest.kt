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
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNotEquals
import org.junit.jupiter.api.Test
import splice.app.provider.ServedProvider
import splice.core.client.SESSION_HEADER
import splice.core.config.UserHome
import splice.core.model.ModelEntry
import splice.core.util.WallClock
import splice.desktop.record.DesktopKey
import splice.desktop.steer.CardConfirmation
import splice.desktop.steer.HelperRequest
import splice.desktop.steer.ProjectAddress
import splice.desktop.steer.ProjectCard
import splice.desktop.steer.ProjectHook
import splice.desktop.steer.ProjectMessage
import splice.desktop.steer.ProjectOrigin
import splice.storage.config.StatePaths
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.StandardCopyOption
import java.nio.file.StandardOpenOption
import java.security.KeyPairGenerator
import java.security.Signature
import java.util.Base64
import java.util.UUID

private const val AFTER_LAUNCH_GRACE = 31_000L
private const val MAIN_TARGET = "local_00000000-0000-4000-8000-000000000001"
private const val CARD_REVISION = "98aadc493c7cd638303da37253da7a1355e9c47a3136d1e8e5bc5d7784726fd5"
private const val DESK_PRESS = "baa6776f-7369-5399-9279-1139fecd49a0"
private const val CLOSE_TOOL = "mcp__session_info__close_decision"
private const val LOAD_TOOL = "ToolSearch"
private const val ROTATIONS = 6
private const val SHORT_ID = 8
private const val HELPER_API = "/api/desktop/project-helper"
private const val PHONE_API = "/api/desktop/project-inbox"
private const val NOTICE = "These threads have ended their turns, were stopped, or wait for the user: "
private const val AGAIN = "The app was quit while you were working. Please continue from where you left off."
private const val PHONE_WORDS = "Visible only in the destination chat"

internal class ProjectHelperHttpTest : DesktopSteerHttpFixture() {
    private var now = 0L
    private val state get() = tempDir.resolve("state")
    private val xdg get() = tempDir.resolve("xdg")
    private val account get() = xdg.resolve("Claude-3p/local-agent-mode-sessions/test/account")
    private val keys = KeyPairGenerator.getInstance("Ed25519").generateKeyPair()
    private val main = address().copy(target = MAIN_TARGET)
    private val helper = address()
    private val target = address()

    private fun address() = ProjectAddress("project", "local_${UUID.randomUUID()}", UUID.randomUUID().toString())

    private fun record(chat: ProjectAddress, stopped: Boolean = false) {
        Files.createDirectories(account.resolve(chat.target.removePrefix("local_").take(SHORT_ID)).resolve("host-cwd"))
        Files.writeString(account.resolve("spaces.json"), """{"spaces":[{"id":"project"}]}""")
        val type = if (chat == main) """"sessionType":"main_chat"""" else """"mainChatSessionId":"${main.target}""""
        Files.writeString(
            account.resolve("${chat.target}.json"),
            """{"sessionId":"${chat.target}","cliSessionId":"${chat.session}","spaceId":"project",""" +
                """"hostLoopMode":true,"stoppedByPerson":$stopped,$type}""",
        )
    }

    private fun card(chat: ProjectAddress = main) = ProjectCard(
        "cmsg_project" + chat.target.removePrefix("local_").replace("-", "") + "79270a67c98d",
        CARD_REVISION,
        "choice",
        1,
    )

    private fun question(chat: ProjectAddress): Path {
        val folder = account.resolve(chat.target.removePrefix("local_").take(SHORT_ID))
        val dir = Files.createDirectories(folder.resolve(UserHome.CLAUDE_DIR).resolve("projects/session"))
        val tool = if (chat == main) "ask_decision" else "request_decision"
        val ask = """{"type":"assistant","message":{"content":[{"type":"tool_use","id":"toolu_ask_fixture",""" +
            """"name":"mcp__session_info__$tool","input":{"question":"Which label?","recommended":0,"options":[""" +
            """{"label":"Blue","consequence":"Print blue"},{"label":"Green","consequence":"Print green"}]}}]}}"""
        val result = """{"type":"user","message":{"content":[""" +
            """{"type":"tool_result","tool_use_id":"toolu_ask_fixture"}]}}"""
        return Files.writeString(dir.resolve("${chat.session}.jsonl"), "$ask\n$result\n")
    }

    private fun pressAtDesk() {
        val audit = account.resolve(MAIN_TARGET.removePrefix("local_").take(SHORT_ID)).resolve("audit.jsonl")
        Files.writeString(
            audit,
            """{"type":"user","uuid":"$DESK_PRESS","message":{"content":"Chose Blue"}}""" + "\n",
            StandardOpenOption.CREATE,
            StandardOpenOption.APPEND,
        )
    }

    private suspend fun rig(cli: Process? = null, additional: List<ServedProvider> = emptyList()): SteerRig {
        listOf(main, helper, target).forEach { record(it) }
        val origin = ProjectOrigin { _, file, id ->
            val process = cli?.toHandle() ?: ProcessHandle.current()
            process.takeIf { it.isAlive && Files.readString(file).contains(id) }
        }
        return steerRig(state, keys, xdg, clock = WallClock { now }, projectOrigin = origin, additional = additional)
    }

    private inner class Calls(val http: HttpClient, val rig: SteerRig) {
        private val key = DesktopKey(StatePaths(baseOverride = state).desktopKeyFile) {}.get()

        suspend fun post(path: String, body: String, bearer: String = rig.mgmtToken) = http.post(path) {
            header(HttpHeaders.Authorization, "Bearer $bearer")
            contentType(ContentType.Application.Json)
            setBody(body)
        }

        suspend fun setup(action: String) = post(HELPER_API, Json.encodeToString(HelperRequest(action, main)))

        suspend fun hook(event: ProjectHook) = post("/hooks/steer/project", Json.encodeToString(event), rig.turnToken)

        suspend fun turn(chat: ProjectAddress, text: String, model: String? = null): JsonObject {
            val localTools = if (model == null) {
                """"tools":[{"name":"ToolSearch"},{"name":"$CLOSE_TOOL"}],"""
            } else {
                ""
            }
            val selector = model ?: "claude-codex--gpt-6.2-sol"
            val body = """{"model":"$selector","max_tokens":200,$localTools""" +
                """"messages":[{"role":"user","content":"$text"},{"role":"system","content":"environment"}]}"""
            val response = http.post("/door/v1/messages") {
                header(HttpHeaders.Authorization, "Bearer $key")
                header(SESSION_HEADER, chat.session)
                contentType(ContentType.Application.Json)
                setBody(body)
            }
            return response.json()
        }

        suspend fun queue(chat: ProjectAddress, id: String) {
            val signer = Signature.getInstance("Ed25519")
            signer.initSign(keys.private)
            val fields = listOf("splice-project/v1", "send", chat.space, chat.target, chat.session, id, PHONE_WORDS)
            signer.update(Json.encodeToString(fields).encodeToByteArray())
            val sig = Base64.getEncoder().encodeToString(signer.sign())
            val packet = ProjectMessage("send", chat.space, chat.target, chat.session, id, PHONE_WORDS, sig)
            assertEquals("queued", post(PHONE_API, Json.encodeToString(packet)).json().str("delivery"))
        }

        fun answer(chat: ProjectAddress, id: String, action: ProjectCard, text: String = PHONE_WORDS): ProjectMessage {
            val fields = listOf(
                "splice-project-card/v1", "send", chat.space, chat.target, chat.session, id, text,
                action.id, action.revision, action.kind, action.choice?.toString().orEmpty(),
            )
            val signer = Signature.getInstance("Ed25519")
            signer.initSign(keys.private)
            signer.update(Json.encodeToString(fields).encodeToByteArray())
            val signature = Base64.getEncoder().encodeToString(signer.sign())
            return ProjectMessage("send", chat.space, chat.target, chat.session, id, text, signature, action)
        }

        suspend fun send(packet: ProjectMessage) = post(PHONE_API, Json.encodeToString(packet))

        suspend fun status(id: String) = http.get("$PHONE_API/$id") {
            header(HttpHeaders.Authorization, "Bearer ${rig.mgmtToken}")
        }.json()

        suspend fun wakeChoice(action: ProjectCard): ProjectHook {
            start()
            question(main)
            assertEquals("queued", send(answer(main, "choose", action)).json().str("delivery"))
            assertEquals(HttpStatusCode.NoContent, poll(main, "another-turn").status)
            turn(helper, "Tool loaded")
            val wake = ProjectHook(main.session, "wake", "start", notice = helper.target)
            assertEquals(helper.target, hook(wake).json().str("thread"))
            val item = poll(main, wake.turn).json()
            assertEquals(PHONE_WORDS, item.str("text"))
            val proof = Json.decodeFromJsonElement(CardConfirmation.serializer(), item.getValue("confirmation"))
            assertEquals(action, proof.card)
            assertEquals(main.target, proof.target)
            assertNotEquals(null, proof.step)
            return wake.copy(event = "ready", token = item.str("id"), confirmation = proof)
        }

        suspend fun poll(chat: ProjectAddress, turn: String = "t") =
            http.get("/hooks/steer/next?session=${chat.session}&turn=$turn&timeout_ms=50") {
                header(HttpHeaders.Authorization, "Bearer ${rig.turnToken}")
            }

        suspend fun start(): String {
            assertEquals("enrolled", setup("enable").json().str("status"))
            val begin = ProjectHook(main.session, "initial", "start")
            val token = hook(begin).json().str("token")
            assertEquals(HttpStatusCode.NoContent, hook(begin).status)
            val result = begin.copy(event = "result", token = token, thread = helper.target)
            assertEquals(HttpStatusCode.NoContent, hook(result).status)
            val answer = turn(helper, "Phone inbox: $token")
            assertEquals("ToolSearch", answer.getValue("content").jsonArray.single().jsonObject.str("name"))
            return token
        }
    }

    private suspend fun HttpResponse.json(): JsonObject {
        assertEquals(HttpStatusCode.OK, status)
        return Json.parseToJsonElement(bodyAsText()).jsonObject
    }

    private fun JsonObject.str(field: String) = getValue(field).jsonPrimitive.content

    @Test
    fun `a local helper step does not switch the provider of its next ordinary request`() =
        UserHome.within(tempDir.resolve("home")) {
            testApplication {
                val served = mutableListOf<Pair<String, String>>()
                val grok = DoorHttpFixture.recordingProvider(
                    "grok",
                    "grok-4.7",
                    listOf(ModelEntry("grok-4.7", "Grok", contextWindow = 200_000)),
                    recorded = served,
                )
                val daemon = rig(additional = listOf(grok))
                routing { daemon.routes.register(this) }
                val calls = Calls(client, daemon)
                val opened = calls.turn(helper, "Start here", "claude-grok--grok-4.7")
                assertEquals("grok-4.7", opened.str("model"))
                calls.start()
                val followUp = calls.turn(helper, "Continue", "haiku")
                assertEquals("grok-4.7", followUp["model"]?.jsonPrimitive?.content, followUp.toString())
                assertEquals(listOf("grok" to "grok-4.7", "grok" to "grok-4.7"), served)
            }
        }

    @Test
    fun `switching off keeps the helper out of phone lists and on reuses it on the next main turn`() =
        UserHome.within(tempDir.resolve("home")) {
            testApplication {
                val daemon = rig()
                routing { daemon.routes.register(this) }
                val calls = Calls(client, daemon)
                calls.start()
                val disabled = calls.setup("disable").json()
                assertEquals("disabled", disabled.str("status"))
                assertEquals(helper.target, disabled.getValue("threads").jsonArray.single().jsonPrimitive.content)
                val retry = "[Your previous response had no visible output. " +
                    "Please continue and produce a user-visible response.]"
                assertNotEquals("msg_1", calls.turn(helper, retry).str("id"))
                val closing = ProjectHook(main.session, "end", "start", notice = helper.target)
                assertEquals(HttpStatusCode.NoContent, calls.hook(closing).status)
                assertNotEquals("msg_1", calls.turn(main, NOTICE + helper.target).str("id"))
                assertNotEquals("msg_1", calls.turn(main, retry).str("id"))
                assertEquals("msg_1", calls.turn(main, "Explain $retry").str("id"))
                assertEquals(HttpStatusCode.NoContent, calls.hook(closing.copy(event = "finish")).status)
                assertEquals("msg_1", calls.turn(main, "ordinary").str("id"))
                assertEquals(HttpStatusCode.NoContent, calls.hook(ProjectHook(main.session, "off", "start")).status)
                assertEquals("enrolled", calls.setup("enable").json().str("status"))
                record(helper.copy(session = UUID.randomUUID().toString()))
                assertEquals(HttpStatusCode.NoContent, calls.hook(ProjectHook(main.session, "changed", "start")).status)
                record(helper)
                val next = calls.hook(ProjectHook(main.session, "back", "start")).json()
                assertEquals(helper.target, next.str("thread"))
            }
        }

    @Test
    fun `explicit Off before enrollment survives restart without waking the main`() =
        UserHome.within(tempDir.resolve("home")) {
            testApplication {
                val daemon = rig()
                routing { daemon.routes.register(this) }
                val calls = Calls(client, daemon)
                assertFalse("explicitlyOff" in calls.setup("status").json())
                assertEquals("true", calls.setup("disable").json().str("explicitlyOff"))
            }
            testApplication {
                val daemon = rig()
                routing { daemon.routes.register(this) }
                val calls = Calls(client, daemon)
                assertEquals("true", calls.setup("status").json().str("explicitlyOff"))
                assertEquals(HttpStatusCode.NoContent, calls.hook(ProjectHook(main.session, "off", "start")).status)
                assertEquals("msg_1", calls.turn(main, "ordinary").str("id"))
                assertEquals("enrolled", calls.setup("enable").json().str("status"))
                assertFalse("explicitlyOff" in calls.setup("status").json())
            }
        }

    @Test
    fun `neither opening a Project nor signed input starts a helper without management enrollment`() =
        UserHome.within(tempDir.resolve("home")) {
            testApplication {
                val daemon = rig()
                routing { daemon.routes.register(this) }
                val calls = Calls(client, daemon)
                val request = Json.encodeToString(HelperRequest("enable", main))
                assertEquals(HttpStatusCode.Unauthorized, calls.post(HELPER_API, request, daemon.turnToken).status)
                calls.queue(main, "phone")
                assertEquals("disabled", calls.setup("status").json().str("status"))
                assertEquals(HttpStatusCode.NoContent, calls.hook(ProjectHook(main.session, "1", "start")).status)
                assertEquals("msg_1", calls.turn(main, "ordinary").str("id"))
            }
        }

    @Test
    fun `only the registered end can relay an opaque wake and only the target gets the signed words`() =
        UserHome.within(tempDir.resolve("home")) {
            testApplication {
                val daemon = rig()
                routing { daemon.routes.register(this) }
                val calls = Calls(client, daemon)
                val original = calls.start()
                calls.queue(target, "thread-input")
                calls.turn(helper, "Read complete")
                val start = ProjectHook(main.session, "wake", "start", notice = helper.target)
                assertEquals(HttpStatusCode.NoContent, calls.hook(start.copy(notice = target.target)).status)
                val rearm = calls.hook(start).json()
                assertEquals(helper.target, rearm.str("thread"))
                assertNotEquals(original, rearm.str("token"))
                assertEquals(HttpStatusCode.NoContent, calls.poll(main).status)
                val end = start.copy(event = "finish")
                val dispatch = calls.hook(end).json()
                assertEquals(target.target, dispatch.str("thread"))
                assertFalse(dispatch.toString().contains(PHONE_WORDS))
                assertEquals(HttpStatusCode.NoContent, calls.hook(end).status)
                val packet = calls.poll(target).json()
                assertEquals(PHONE_WORDS, packet.str("text"))
                val ready = ProjectHook(target.session, "t", "ready", token = packet.str("id"))
                assertEquals(HttpStatusCode.NoContent, calls.hook(ready).status)
                val step = calls.turn(target, "Phone inbox: " + dispatch.str("token"))
                assertEquals("ToolSearch", step.getValue("content").jsonArray.single().jsonObject.str("name"))
                assertEquals("msg_1", calls.turn(target, "actual words").str("id"))
                val notice = NOTICE + target.target
                val report = ProjectHook(main.session, "report", "start", notice = target.target)
                assertEquals(HttpStatusCode.NoContent, calls.hook(report).status)
                assertEquals("end_turn", calls.turn(main, notice).str("stop_reason"))
                assertEquals("end_turn", calls.turn(main, notice).str("stop_reason"))
                assertEquals(HttpStatusCode.NoContent, calls.hook(report.copy(event = "finish")).status)
                assertEquals("msg_1", calls.turn(main, notice).str("id"))
            }
        }

    @Test
    fun `a crash during the wake names the registered helper and preserves the queued message`() =
        UserHome.within(tempDir.resolve("home")) {
            testApplication {
                val daemon = rig()
                routing { daemon.routes.register(this) }
                val calls = Calls(client, daemon)
                calls.start()
                calls.queue(main, "interrupted")
                calls.turn(helper, "Tool loaded")
                now += AFTER_LAUNCH_GRACE
                val receipt = client.get("$PHONE_API/interrupted") {
                    header(HttpHeaders.Authorization, "Bearer ${daemon.mgmtToken}")
                }.json()
                assertEquals("queued", receipt.str("delivery"))
                assertEquals(
                    "Your message is saved; at the computer, choose … → Open in Claude once on this " +
                        "Project's Phone messages (automatic) thread, not just the side panel.",
                    receipt.str("reason"),
                )
                val wake = ProjectHook(main.session, "recover", "start", notice = helper.target)
                assertEquals(helper.target, calls.hook(wake).json().str("thread"))
                assertEquals(PHONE_WORDS, calls.poll(main, "recover").json().str("text"))
            }
        }

    @Test
    fun `a known miss at the end of a wake releases the next turn without another send`() =
        UserHome.within(tempDir.resolve("home")) {
            testApplication {
                val daemon = rig()
                routing { daemon.routes.register(this) }
                val calls = Calls(client, daemon)
                calls.start()
                calls.queue(main, "edge")
                calls.turn(helper, "Tool loaded")
                val wake = ProjectHook(main.session, "first", "start", notice = helper.target)
                val token = calls.hook(wake).json().str("token")
                val first = calls.poll(main, "first").json().str("id")
                val body = """{"id":"$first","status":"missed"}"""
                val missed = calls.post("/hooks/steer/receipt", body, daemon.turnToken)
                assertEquals(HttpStatusCode.OK, missed.status)
                calls.hook(wake.copy(event = "finish"))
                calls.turn(helper, "Phone inbox: $token")
                assertEquals("end_turn", calls.turn(helper, "Tool loaded").str("stop_reason"))
                assertEquals(helper.target, calls.hook(wake.copy(turn = "second")).json().str("thread"))
                val next = calls.poll(main, "second").json()
                assertNotEquals(first, next.str("id"))
                assertEquals(PHONE_WORDS, next.str("text"))
            }
        }

    private fun permissionCase(test: suspend Calls.(Process) -> Unit) =
        UserHome.within(tempDir.resolve("home")) {
            val cli = ProcessBuilder("cat").start()
            try {
                testApplication {
                    val daemon = rig(cli)
                    routing { daemon.routes.register(this) }
                    val calls = Calls(client, daemon)
                    calls.start()
                    calls.test(cli)
                }
            } finally {
                cli.outputStream.close()
                cli.waitFor()
            }
        }

    @Test
    fun `permission waits stay on the computer and hold signed input without answering the prompt`() =
        permissionCase {
            val event = ProjectHook(target.session, "t", "permission")
            assertEquals(HttpStatusCode.NoContent, hook(event).status)
            queue(target, "waiting")
            val receipt = http.get("$PHONE_API/waiting") {
                header(HttpHeaders.Authorization, "Bearer ${rig.mgmtToken}")
            }.json()
            assertEquals("queued", receipt.str("delivery"))
            assertEquals(
                "A permission question is open in Claude Desktop; answer it at the computer.",
                receipt.str("reason"),
            )
            assertEquals(HttpStatusCode.NoContent, poll(target).status)
            assertEquals(HttpStatusCode.NoContent, hook(event.copy(event = "clear")).status)
            assertEquals(PHONE_WORDS, poll(target).json().str("text"))
            hook(event.copy(session = main.session))
            val status = setup("status").json()
            assertEquals("permission", status.str("status"))
            assertEquals(helper.target, status.getValue("threads").jsonArray.single().jsonPrimitive.content)
        }

    @Test
    fun `a new turn releases a permission whose clear never came but a duplicate start does not`() =
        permissionCase {
            val waiting = ProjectHook(target.session, "old", "permission")
            hook(waiting)
            queue(target, "next-turn")
            hook(waiting.copy(event = "start"))
            assertEquals(HttpStatusCode.NoContent, poll(target, "old").status)
            hook(waiting.copy(turn = "new", event = "start"))
            assertEquals(PHONE_WORDS, poll(target, "new").json().str("text"))
        }

    @Test
    fun `a dead main no longer reports a permission question even before its next turn`() =
        permissionCase { cli ->
            hook(ProjectHook(main.session, "lost", "permission"))
            queue(target, "dead-main")
            assertEquals("permission", setup("status").json().str("status"))
            cli.outputStream.close()
            assertEquals(0, cli.waitFor())
            assertEquals("interrupted", setup("status").json().str("status"))
            val receipt = http.get("$PHONE_API/dead-main") {
                header(HttpHeaders.Authorization, "Bearer ${rig.mgmtToken}")
            }.json()
            assertEquals("queued", receipt.str("delivery"))
            assertFalse(receipt.str("reason").contains("permission"))
        }

    private fun JsonObject.tool() = getValue("content").jsonArray.single().jsonObject

    @Test
    fun `only one signed open option can become a native close tool and the next request goes upstream`() =
        UserHome.within(tempDir.resolve("home")) {
            testApplication {
                val daemon = rig()
                routing { daemon.routes.register(this) }
                val calls = Calls(client, daemon)
                val ready = calls.wakeChoice(card())
                calls.hook(ready)
                val close = calls.turn(main, NOTICE + helper.target).tool()
                assertEquals(CLOSE_TOOL, close.str("name"))
                assertEquals(ready.confirmation?.step, close.str("id"))
                val args = close.getValue("input").jsonObject
                assertEquals(setOf("message_id", "chose"), args.keys)
                assertEquals(card().id, args.str("message_id"))
                assertEquals("1", args.str("chose"))
                assertEquals(ready.token, calls.hook(ready.copy(event = "confirm")).json().str("token"))
                assertEquals(LOAD_TOOL, calls.turn(main, NOTICE + helper.target).tool().str("name"))
                assertEquals("msg_1", calls.turn(main, "I chose Green").str("id"))
            }
        }

    @Test
    fun `tampered choices and stale revisions cannot obtain a ticket and desk presses win before claim`() =
        UserHome.within(tempDir.resolve("home")) {
            testApplication {
                val daemon = rig()
                routing { daemon.routes.register(this) }
                val calls = Calls(client, daemon)
                question(main)
                val original = calls.answer(main, "desk", card())
                assertEquals(HttpStatusCode.Forbidden, calls.send(original.copy(card = card().copy(choice = 0))).status)
                val stale = calls.answer(main, "stale", card().copy(revision = "old"))
                assertEquals("card_changed", calls.send(stale).json().str("card"))
                val alias = calls.answer(main, "alias", card().copy(id = card().id.replace("project", "other")))
                assertEquals("not_sent", calls.send(alias).json().str("delivery"))
                assertEquals("queued", calls.send(original).json().str("delivery"))
                pressAtDesk()
                assertEquals(HttpStatusCode.NoContent, calls.poll(main).status)
                assertEquals("answered_at_desk", calls.status("desk").str("card"))
                assertEquals("not_sent", calls.send(original).json().str("delivery"))
            }
        }

    @Test
    fun `a desk press between ready and dispatch can neither steer nor close`() =
        UserHome.within(tempDir.resolve("home")) {
            testApplication {
                val daemon = rig()
                routing { daemon.routes.register(this) }
                val calls = Calls(client, daemon)
                val ready = calls.wakeChoice(card())
                calls.hook(ready)
                pressAtDesk()
                assertEquals(LOAD_TOOL, calls.turn(main, NOTICE + helper.target).tool().str("name"))
                assertEquals(HttpStatusCode.NoContent, calls.hook(ready.copy(event = "confirm")).status)
            }
        }

    @Test
    fun `a replacement transcript cannot reuse the open decision indexed before ready`() =
        UserHome.within(tempDir.resolve("home")) {
            testApplication {
                val daemon = rig()
                routing { daemon.routes.register(this) }
                val calls = Calls(client, daemon)
                val ready = calls.wakeChoice(card())
                calls.hook(ready)
                val chat = account.resolve(MAIN_TARGET.removePrefix("local_").take(SHORT_ID))
                val log = chat.resolve(UserHome.CLAUDE_DIR).resolve("projects/session/${main.session}.jsonl")
                val replacement = Files.writeString(tempDir.resolve("replaced"), Files.readString(log))
                Files.move(replacement, log, StandardCopyOption.REPLACE_EXISTING)
                assertEquals(LOAD_TOOL, calls.turn(main, NOTICE + helper.target).tool().str("name"))
                assertEquals(HttpStatusCode.NoContent, calls.hook(ready.copy(event = "confirm")).status)
            }
        }

    @Test
    fun `an incorrect ready and a late correct one never authorize a close on retry`() =
        UserHome.within(tempDir.resolve("home")) {
            testApplication {
                val daemon = rig()
                routing { daemon.routes.register(this) }
                val calls = Calls(client, daemon)
                val ready = calls.wakeChoice(card())
                val wrong = ready.confirmation?.copy(card = card().copy(choice = 0))
                calls.hook(ready.copy(confirmation = wrong))
                calls.hook(ready.copy(turn = "wrong"))
                calls.hook(ready.copy(token = "wrong"))
                assertEquals(LOAD_TOOL, calls.turn(main, NOTICE + helper.target).tool().str("name"))
                calls.hook(ready)
                assertEquals(LOAD_TOOL, calls.turn(main, NOTICE + helper.target).tool().str("name"))
                assertEquals(ready.token, calls.hook(ready.copy(event = "confirm")).json().str("token"))
            }
        }

    @Test
    fun `own words and skip leave the question open and only skip requires a matching quote`() =
        UserHome.within(tempDir.resolve("home")) {
            testApplication {
                val daemon = rig()
                routing { daemon.routes.register(this) }
                val calls = Calls(client, daemon)
                question(target)
                val quote = "> Which label?\n\n"
                for ((kind, answer) in mapOf("own" to "Other words", "skip" to "Skip this question")) {
                    val intent = card(target).copy(kind = kind, choice = null)
                    if (kind == "skip") {
                        val invalid = calls.answer(target, "wrong-$kind", intent, answer)
                        assertEquals("not_sent", calls.send(invalid).json().str("delivery"))
                    }
                    val message = calls.answer(target, kind, intent, quote + answer)
                    assertEquals("queued", calls.send(message).json().str("delivery"))
                    val received = calls.poll(target).json()
                    assertEquals(quote + answer, received.str("text"))
                    val receipt = """{"id":"${received.str("id")}","status":"entered"}"""
                    calls.post("/hooks/steer/receipt", receipt, daemon.turnToken)
                    assertEquals("open", calls.status(kind).str("card"))
                    assertEquals("entered", calls.send(message).json().str("delivery"))
                }
            }
        }

    private fun closeLine(choice: String = "") =
        """{"type":"assistant","message":{"content":[{"type":"tool_use","id":"toolu_close_fixture",""" +
            """"name":"$CLOSE_TOOL","input":{"message_id":"${card().id}"$choice}}]}}""" + "\n" +
            """{"type":"user","message":{"content":[{"type":"tool_result","tool_use_id":"toolu_close_fixture"}]}}"""

    private suspend fun Calls.own(id: String, expected: String, revision: String = CARD_REVISION) {
        val intent = card().copy(kind = "own", choice = null, revision = revision)
        val text = "> Which label?\n\nMy answer: $id"
        val packet = answer(main, id, intent, text)
        assertEquals("queued", send(packet).json().str("delivery"))
        val entry = poll(main, id).json()
        assertEquals(text, entry.str("text"))
        assertFalse("confirmation" in entry)
        val receipt = """{"id":"${entry.str("id")}","status":"entered"}"""
        post("/hooks/steer/receipt", receipt, rig.turnToken)
        assertEquals(expected, status(id).str("card"))
        assertEquals("entered", send(packet).json().str("delivery"))
    }

    @Test
    fun `typed answers enter despite a missing changed withdrawn or answered question`() =
        UserHome.within(tempDir.resolve("home")) {
            testApplication {
                val daemon = rig()
                routing { daemon.routes.register(this) }
                val calls = Calls(client, daemon)
                calls.own("missing", "card_unavailable")
                val file = question(main)
                calls.own("changed", "card_changed", "old")
                Files.writeString(file, closeLine() + "\n", StandardOpenOption.APPEND)
                calls.own("withdrawn", "withdrawn")
                question(main)
                calls.own("reopened", "open")
                Files.writeString(file, closeLine(""","chose":0""") + "\n", StandardOpenOption.APPEND)
                calls.own("closed", "answered")
                pressAtDesk()
                calls.own("desk", "answered_at_desk")
            }
        }

    @Test
    fun `decision logs follow complete appends and discard facts after truncation and replacement`() =
        UserHome.within(tempDir.resolve("home")) {
            testApplication {
                val daemon = rig()
                routing { daemon.routes.register(this) }
                val calls = Calls(client, daemon)
                val file = question(main)
                val original = Files.readString(file)
                val packet = calls.answer(main, "pending", card())
                assertEquals("queued", calls.send(packet).json().str("delivery"))
                Files.writeString(file, closeLine(), StandardOpenOption.APPEND)
                assertEquals("queued", calls.status("pending").str("delivery"))
                Files.writeString(file, "\n", StandardOpenOption.APPEND)
                assertEquals("withdrawn", calls.status("pending").str("card"))
                Files.writeString(file, original)
                assertEquals("queued", calls.send(calls.answer(main, "again", card())).json().str("delivery"))
                val replacement = Files.writeString(tempDir.resolve("replacement"), original.replace("Blue", "Pink"))
                Files.move(replacement, file, StandardCopyOption.REPLACE_EXISTING)
                assertEquals("card_changed", calls.status("again").str("card"))
            }
        }

    @Test
    fun `six automatic resumes alternate two approved helpers without starting a third`() =
        UserHome.within(tempDir.resolve("home")) {
            testApplication {
                val daemon = rig()
                routing { daemon.routes.register(this) }
                val calls = Calls(client, daemon)
                calls.start()
                var active = helper
                repeat(ROTATIONS) { n ->
                    calls.turn(active, AGAIN)
                    val begin = ProjectHook(main.session, "resume-$n", "start", notice = active.target)
                    val command = calls.hook(begin).json()
                    val successor = if (active == helper) target else helper
                    if (n == 0) {
                        assertFalse("thread" in command)
                    } else {
                        assertEquals(successor.target, command.str("thread"))
                    }
                    val token = command.str("token")
                    val created = begin.copy(event = "result", token = token, thread = successor.target)
                    assertEquals(HttpStatusCode.NoContent, calls.hook(created).status)
                    val step = calls.turn(successor, "Phone inbox: $token")
                    assertEquals("ToolSearch", step.getValue("content").jsonArray.single().jsonObject.str("name"))
                    val pair = calls.setup("status").json().getValue("threads").jsonArray
                    assertEquals(setOf(helper.target, target.target), pair.map { it.jsonPrimitive.content }.toSet())
                    active = successor
                }
            }
        }

    @Test
    fun `a clean continuation reserves a successor but a deliberate Stop prevents rearm`() =
        UserHome.within(tempDir.resolve("home")) {
            testApplication {
                val daemon = rig()
                routing { daemon.routes.register(this) }
                val calls = Calls(client, daemon)
                val token = calls.start()
                calls.turn(helper, AGAIN)
                val start = ProjectHook(main.session, "next", "start", notice = helper.target)
                record(helper, stopped = true)
                assertEquals(HttpStatusCode.NoContent, calls.hook(start).status)
                record(helper)
                val command = calls.hook(start).json()
                assertNotEquals(token, command.str("token"))
                assertFalse("thread" in command)
                assertEquals(HttpStatusCode.NoContent, calls.hook(start).status)
                assertEquals("disabled", calls.setup("disable").json().str("status"))
                assertEquals("msg_1", calls.turn(main, NOTICE + helper.target).str("id"))
            }
        }
}
