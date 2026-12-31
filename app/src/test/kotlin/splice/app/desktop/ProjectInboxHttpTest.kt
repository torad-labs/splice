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
import io.ktor.server.routing.route
import io.ktor.server.routing.routing
import io.ktor.server.testing.testApplication
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNotEquals
import org.junit.jupiter.api.Test
import splice.core.config.UserHome
import splice.core.util.WallClock
import splice.desktop.steer.ProjectMessage
import splice.desktop.steer.ProjectOrigin
import splice.storage.config.StatePaths
import java.nio.file.Files
import java.nio.file.Path
import java.security.KeyPairGenerator
import java.security.Signature
import java.util.Base64
import java.util.UUID

private const val INBOX = "/api/desktop/project-inbox"
private const val SPACE = "space-123"
private const val EXACT = "  first line\nhttps://example.org/é?q=⚡\nlast line  "
private const val RECEIPT_LOST = 31_000L

internal class ProjectInboxHttpTest : DesktopSteerHttpFixture() {
    private val keys = KeyPairGenerator.getInstance("Ed25519").generateKeyPair()
    private val target = "local_${UUID.randomUUID()}"
    private val session = UUID.randomUUID().toString()
    private val state get() = tempDir.resolve("state")
    private val xdg get() = tempDir.resolve("xdg")
    private val pending get() = StatePaths(baseOverride = state).projectInbox.resolve("pending.json")
    private var now = 1L

    private fun chat(archived: Boolean = false, parent: String? = null): Path {
        val account = Files.createDirectories(xdg.resolve("Claude-3p/local-agent-mode-sessions/user/org"))
        Files.writeString(account.resolve("spaces.json"), """{"spaces":[{"id":"$SPACE"}]}""")
        val type = if (parent == null) """"sessionType":"main_chat"""" else """"mainChatSessionId":"$parent""""
        return Files.writeString(
            account.resolve("$target.json"),
            """{"sessionId":"$target","cliSessionId":"$session","hostLoopMode":true,"spaceId":"$SPACE",""" +
                """"isArchived":$archived,$type}""",
        )
    }

    private fun sign(fields: List<String>): String {
        val signer = Signature.getInstance("Ed25519")
        signer.initSign(keys.private)
        signer.update(Json.encodeToString(fields).encodeToByteArray())
        return Base64.getEncoder().encodeToString(signer.sign())
    }

    private fun message(id: String, action: String = "send", text: String = EXACT, space: String = SPACE) =
        ProjectMessage(
            action,
            space,
            target,
            session,
            id,
            text,
            sign(listOf("splice-project/v1", action, space, target, session, id, text)),
        )

    private inner class Bridge(val client: HttpClient, val rig: SteerRig, val root: String = "") {
        suspend fun send(item: ProjectMessage, token: String = rig.mgmtToken) = client.post(root + INBOX) {
            header(HttpHeaders.Authorization, "Bearer $token")
            contentType(ContentType.Application.Json)
            setBody(Json.encodeToString(item))
        }

        suspend fun status(id: String) = client.get("$root$INBOX/$id") {
            header(HttpHeaders.Authorization, "Bearer ${rig.mgmtToken}")
        }

        suspend fun poll(cli: String = session, wait: String = "50", turn: String = "one") =
            client.get("$root/hooks/steer/next?session=$cli&timeout_ms=$wait&turn=$turn") {
                header(HttpHeaders.Authorization, "Bearer ${rig.turnToken}")
            }

        suspend fun report(ticket: String, result: String) = client.post("$root/hooks/steer/receipt") {
            header(HttpHeaders.Authorization, "Bearer ${rig.turnToken}")
            contentType(ContentType.Application.Json)
            setBody("""{"id":"$ticket","status":"$result"}""")
        }
    }

    // Ktor's in-process client has no TCP peer. Model that transport only, keep all on-disk checks real.
    private suspend fun rig() = steerRig(
        state,
        keys,
        xdg,
        clock = WallClock { now },
        projectOrigin = ProjectOrigin { _, file, cli ->
            ProcessHandle.current().takeIf { file.fileName.toString() == "$target.json" && cli == session }
        },
    )

    private suspend fun HttpResponse.value(name: String = "delivery"): String {
        assertEquals(HttpStatusCode.OK, status)
        return Json.parseToJsonElement(bodyAsText()).jsonObject.getValue(name).jsonPrimitive.content
    }

    @Test
    fun `an old dual claim cannot replay or hide a newer message after upgrade`() =
        UserHome.within(tempDir.resolve("home")) {
            chat()
            testApplication {
                val daemon = rig()
                routing { daemon.routes.register(this) }
                val phone = Bridge(client, daemon)
                assertEquals("queued", phone.send(message("old")).value())
                assertEquals("queued", phone.send(message("new", text = "Fresh")).value())
            }
            // A previous release allowed the retiring gateway to record this ID independently.
            val record = StatePaths(baseOverride = state).desktopSteerFile
            val previous = """
                {"version":1,"accepted":{"old":{"id":"old","target":"$target","digest":"prior",
                "delivery":"unknown","updatedAtMs":1,"owner":"$session"}}}
            """.trimIndent()
            Files.writeString(record, previous)
            testApplication {
                val daemon = rig()
                routing { daemon.routes.register(this) }
                val phone = Bridge(client, daemon)
                assertEquals("Fresh", phone.poll().value("text"))
                assertEquals("unknown", phone.status("old").value())
                assertEquals("cancelled", phone.send(message("old", action = "cancel")).value())
                assertEquals(previous, Files.readString(record))
            }
        }

    @Test
    fun `only the signed verb destination and original exact words reach a waiting mod`() =
        UserHome.within(tempDir.resolve("home")) {
            testApplication {
                chat()
                val daemon = rig()
                routing { daemon.routes.register(this) }
                val phone = Bridge(client, daemon)
                val item = message("phone-1")
                assertEquals(HttpStatusCode.Unauthorized, phone.send(item, daemon.turnToken).status)
                val wrongPurpose = sign(listOf("splice-cowork/v1", target, item.id, EXACT))
                listOf(
                    item.copy(signature = wrongPurpose),
                    item.copy(action = "cancel"),
                    item.copy(text = EXACT.trim()),
                    item.copy(space = "another"),
                    item.copy(session = "wrong"),
                    item.copy(id = "another"),
                    item.copy(target = "local_${UUID.randomUUID()}"),
                ).forEach { assertEquals(HttpStatusCode.Forbidden, phone.send(it).status) }
                assertEquals(HttpStatusCode.BadRequest, phone.send(message("other", "allow")).status)
                assertEquals(HttpStatusCode.NotFound, phone.status(item.id).status)
                coroutineScope {
                    val held = async { phone.poll(wait = "5000") }
                    daemon.steer.awaitWaiting(session, held)
                    assertEquals("queued", phone.send(item).value())
                    val packet = Json.parseToJsonElement(held.await().bodyAsText()).jsonObject
                    assertEquals("true", packet.getValue("asUser").jsonPrimitive.content)
                    assertEquals(EXACT, packet.getValue("text").jsonPrimitive.content)
                    val ticket = packet.getValue("id").jsonPrimitive.content
                    assertNotEquals(item.id, ticket)
                    assertEquals(HttpStatusCode.NotFound, phone.report(item.id, "entered").status)
                    assertEquals("taken", phone.send(message(item.id, "cancel")).value())
                    assertEquals(HttpStatusCode.OK, phone.report(ticket, "entered").status)
                }
                assertEquals("entered", phone.send(item).value())
                assertEquals(HttpStatusCode.Conflict, phone.send(message(item.id, text = "different")).status)
                assertFalse(Files.readString(pending).contains("first line"))
                assertFalse(phone.status(item.id).bodyAsText().contains("first line"))
            }
        }

    @Test
    fun `queued words survive restart with stable priority and cancellation even before a delayed send`() =
        UserHome.within(tempDir.resolve("home")) {
            testApplication {
                chat()
                val daemon = rig()
                routing { daemon.routes.register(this) }
                val phone = Bridge(client, daemon)
                for (id in listOf("a", "b", "c", "d", "e")) {
                    assertEquals("queued", phone.send(message(id, text = "word-$id")).value())
                }
                assertEquals("cancelled", phone.send(message("b", "cancel", "word-b")).value())
                assertEquals("cancelled", phone.send(message("late", "cancel")).value())
                for (id in listOf("e", "d", "e")) {
                    assertEquals("queued", phone.send(message(id, "hurry", "word-$id")).value())
                }
            }
            testApplication {
                val daemon = rig()
                routing { daemon.routes.register(this) }
                val phone = Bridge(client, daemon)
                assertEquals("cancelled", phone.send(message("late")).value())
                assertEquals("cancelled", phone.send(message("b", text = "word-b")).value())
                for (id in listOf("e", "d", "a", "c")) {
                    val body = Json.parseToJsonElement(phone.poll().bodyAsText()).jsonObject
                    assertEquals("word-$id", body.getValue("text").jsonPrimitive.content)
                    val ticket = body.getValue("id").jsonPrimitive.content
                    assertEquals(HttpStatusCode.OK, phone.report(ticket, "entered").status)
                }
                assertEquals(HttpStatusCode.NoContent, phone.poll().status)
            }
        }

    @Test
    fun `overlapping daemons claim once and only a proven miss unlocks another attempt`() =
        UserHome.within(tempDir.resolve("home")) {
            testApplication {
                chat()
                val first = rig()
                val second = rig()
                routing {
                    route("/first") { first.routes.register(this) }
                    route("/second") { second.routes.register(this) }
                }
                val before = Bridge(client, first, "/first")
                val after = Bridge(client, second, "/second")
                val item = message("restart")
                assertEquals("queued", before.send(item).value())
                val polls = coroutineScope {
                    val concurrent = async { before.poll() }
                    listOf(after.poll(), concurrent.await())
                }
                assertEquals(HttpStatusCode.NoContent, polls.single { it.status != HttpStatusCode.OK }.status)
                val old = polls.single { it.status == HttpStatusCode.OK }.value("id")
                assertEquals("taken", after.send(item).value())
                assertEquals(HttpStatusCode.OK, after.report(old, "missed").status)
                assertEquals(HttpStatusCode.NoContent, before.poll().status)
                val current = before.poll(turn = "two").value("id")
                assertNotEquals(old, current)
                assertEquals(HttpStatusCode.NotFound, before.report(old, "entered").status)
                now += RECEIPT_LOST
                assertEquals("unknown", after.status(item.id).value())
                assertEquals("unknown", before.send(item).value())
                assertEquals(HttpStatusCode.NoContent, after.poll().status)
                val beforeCommit = Files.readString(pending)
                assertEquals(HttpStatusCode.OK, before.report(current, "unknown").status)
                assertFalse(Files.readString(pending).contains("first line"))
                assertEquals(HttpStatusCode.OK, after.report(current, "entered").status)
                // A crash after the terminal stamp but before the queue rewrite leaves precisely this older file.
                Files.writeString(pending, beforeCommit)
                assertEquals("entered", before.send(item).value())
                assertEquals(HttpStatusCode.OK, before.report(current, "missed").status)
                assertEquals("entered", after.status(item.id).value())
                assertEquals(HttpStatusCode.NoContent, after.poll().status)
            }
        }

    @Test
    fun `archive parent account and key are checked at handoff without discarding the queue`() =
        UserHome.within(tempDir.resolve("home")) {
            testApplication {
                val file = chat()
                val daemon = rig()
                routing { daemon.routes.register(this) }
                val phone = Bridge(client, daemon)
                val item = message("project")
                assertEquals(HttpStatusCode.NotFound, phone.send(message("other", space = "wrong-space")).status)
                val main = "local_${UUID.randomUUID()}"
                chat(parent = main)
                assertEquals(HttpStatusCode.NotFound, phone.send(item).status)
                Files.writeString(
                    file.resolveSibling("$main.json"),
                    """{"sessionId":"$main","spaceId":"$SPACE","hostLoopMode":true,"sessionType":"main_chat"}""",
                )
                assertEquals("queued", phone.send(item).value())
                assertEquals(HttpStatusCode.NoContent, phone.poll("another-session").status)
                chat(archived = true, parent = main)
                assertEquals(HttpStatusCode.NoContent, phone.poll().status)
                chat(parent = main)
                val pub = state.resolve("torad-code.pub")
                val pem = Files.readString(pub)
                Files.writeString(pub, "missing")
                assertEquals(HttpStatusCode.NoContent, phone.poll().status)
                Files.writeString(pub, pem)
                assertEquals("queued", phone.status(item.id).value())
                assertEquals(EXACT, phone.poll().value("text"))
            }
        }

    @Test
    fun `a changed CLI or archived or removed chat explains why queued words cannot leave`() =
        UserHome.within(tempDir.resolve("home")) {
            testApplication {
                val file = chat()
                val daemon = rig()
                routing { daemon.routes.register(this) }
                val phone = Bridge(client, daemon)
                val item = message("stale")
                assertEquals("queued", phone.send(item).value())
                val next = UUID.randomUUID().toString()
                Files.writeString(file, Files.readString(file).replace(session, next))
                assertEquals("session_changed", phone.status(item.id).value("reason"))
                assertEquals(HttpStatusCode.NoContent, phone.poll(next).status)
                assertEquals(HttpStatusCode.NoContent, phone.poll().status)
                chat(archived = true)
                assertEquals("archived", phone.status(item.id).value("reason"))
                chat()
                Files.writeString(
                    file.resolveSibling("spaces.json"),
                    """{"spaces":[{"id":"$SPACE","isArchived":true}]}""",
                )
                assertEquals("archived", phone.status(item.id).value("reason"))
                Files.move(file, file.resolveSibling("removed"))
                assertEquals("gone", phone.status(item.id).value("reason"))
                assertEquals("queued", phone.status(item.id).value())
                assertEquals("cancelled", phone.send(message(item.id, "cancel")).value())
            }
        }

    @Test
    fun `a shared hook key and claimed CLI cannot collect a Project without its registered process`() =
        UserHome.within(tempDir.resolve("home")) {
            testApplication {
                chat()
                val daemon = steerRig(state, keys, xdg)
                routing { daemon.routes.register(this) }
                val phone = Bridge(client, daemon)
                assertEquals("queued", phone.send(message("private")).value())
                assertEquals(HttpStatusCode.NoContent, phone.poll().status)
                assertEquals("queued", phone.status("private").value())
            }
        }

    @Test
    fun `unreadable pending records are neither replaced nor quoted to the caller`() =
        UserHome.within(tempDir.resolve("home")) {
            testApplication {
                chat()
                val daemon = rig()
                routing { daemon.routes.register(this) }
                val phone = Bridge(client, daemon)
                assertEquals("queued", phone.send(message("one")).value())
                val damaged = "[broken-private-words"
                Files.writeString(pending, damaged)
                val failed = phone.send(message("two"))
                assertEquals(HttpStatusCode.InternalServerError, failed.status)
                assertFalse(failed.bodyAsText().contains(damaged))
                assertEquals(HttpStatusCode.NoContent, phone.poll().status)
                assertEquals(damaged, Files.readString(pending))
            }
        }
}
