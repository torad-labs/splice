// NEW: Dec 29, 2026: a writer asks how far its send to a Desktop Project chat got, and the chat's own files show that
// the message's command started. The id was used before, for a message the journal has rolled away since, and what that
// one left behind, in Desktop's steering or in the state of an older wake, does not hide the start of this one.
package splice.app.desktop

import io.ktor.client.request.get
import io.ktor.client.statement.bodyAsText
import io.ktor.server.routing.get
import io.ktor.server.routing.routing
import io.ktor.server.testing.testApplication
import kotlinx.coroutines.async
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.yield
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonObject
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import splice.core.util.JsonScalars
import splice.core.util.LogSink
import splice.core.util.Utf8Digest
import splice.desktop.steer.DesktopPeerDirectDelivery
import splice.desktop.steer.DesktopSteer
import splice.desktop.steer.SignedSteerPaths
import splice.desktop.steer.SignedSteerVerifier
import splice.desktop.steer.SteerDelivery
import splice.sessions.peer.store.PeerRequest
import splice.sessions.peer.store.PeerStore
import splice.sessions.peercontrol.PeerParts
import splice.sessions.peercontrol.PeerSelfRoutes
import splice.sessions.peercontrol.PeerServiceSource
import splice.sessions.peercontrol.PeerServices
import splice.sessions.peerhost.PeerMailbox
import splice.sessions.registry.RouteOfPid
import splice.sessions.registry.SessionRegistry
import splice.sessions.registry.SessionRoute
import java.nio.file.Files
import java.nio.file.Path

private const val PROJECT_CHAT = "dp-0123456789abcdef0123456789ab"
private const val SENDER = "worker-5"
private const val REUSED = "wake-1"
private const val WORDS = "Message from the session $SENDER (mail $REUSED):\n\nhello"

// The earlier message's command started at half a second, before the letter was journaled at two.
private const val EARLIER_MS = 500L
private const val JOURNALED_MS = 2_000L

class DesktopCommandStartStatusTest {
    @TempDir
    lateinit var dir: Path

    private val state by lazy { dir.resolve("state") }
    private val xdg by lazy { dir.resolve("xdg") }
    private val desktop by lazy { xdg.resolve("claude-splice/Claude-3p") }
    private val account by lazy { desktop.resolve("local-agent-mode-sessions/01234567/89abcdef") }
    private val chat by lazy { Files.createDirectories(account.resolve("12345678")) }
    private val steer by lazy {
        val paths = SignedSteerPaths(state, xdg)
        DesktopSteer(
            state.resolve("desktop-steer.json"),
            SignedSteerVerifier(paths.keyPaths()),
            paths = paths,
            clock = { EARLIER_MS },
            waitForModMs = 0L,
        )
    }

    private fun started(uuid: String, at: String) =
        """{"type":"command_lifecycle","state":"started","command_uuid":"$uuid","timestamp":"$at"}""" + "\n"

    /** The audit log shows this message's command start, after [before]. */
    private fun audit(before: String = "") {
        val prompt = buildJsonObject {
            put("type", "user")
            put("uuid", "now")
            putJsonObject("message") { put("content", WORDS) }
        }
        Files.writeString(chat.resolve("audit.jsonl"), before + "$prompt\n" + started("now", "2026-01-01T12:34:56Z"))
    }

    private fun line(name: String, file: String, row: JsonObject) {
        val peer = Files.createDirectories(state.resolve("peers/$name"))
        Files.writeString(peer.resolve(file), "$row\n")
    }

    /** What the writer of the letter reads of its send. */
    private fun status(): String? {
        var status: String? = null
        testApplication {
            val store = PeerStore(dir.resolve("settings"))
            val cwd = Files.createDirectories(chat.resolve("host-cwd"))
            store.register(PeerRequest(PROJECT_CHAT, cwd.toString(), listOf("*")), emptySet())
            store.register(PeerRequest(SENDER, dir.toString(), listOf("*")), emptySet())
            val key = Files.readString(store.keyFile(SENDER)).trim()
            val principal = checkNotNull(store.principal("Bearer $key"))
            line(PROJECT_CHAT, "journal.jsonl", letter())
            line(SENDER, "outbox.jsonl", send())
            val mail = PeerMailbox(store, state, LogSink { })
            val sessions = SessionRegistry(dir.resolve("sessions"), RouteOfPid { SessionRoute.Unknown })
            val delivery =
                DesktopPeerDirectDelivery(steer = { steer }, mail = { mail }, log = LogSink { }, store = store)
            val services = PeerServiceSource { PeerServices(mail = mail) }
            val self = PeerSelfRoutes(
                PeerParts(store, sessions, null, services, LogSink { }, desktopDelivery = delivery),
            )
            application { routing { get("/sent/{msgId}") { self.sent(call, principal) } } }
            val answer = client.get("/sent/$REUSED").bodyAsText()
            status = JsonScalars.str(Json.parseToJsonElement(answer).jsonObject, "status")
            delivery.close()
        }
        return status
    }

    private fun letter() = buildJsonObject {
        put("seq", 1L)
        put("at", JOURNALED_MS)
        put("kind", "message")
        put("id", REUSED)
        put("auth", "token")
        putJsonObject("from") {
            put("name", SENDER)
            put("claimedName", SENDER)
            put("check", "registered")
        }
        put("text", "hello")
    }

    private fun send() = buildJsonObject {
        put("at", JOURNALED_MS)
        put("id", REUSED)
        putJsonObject("to") { put("name", PROJECT_CHAT) }
        put("bytes", 5)
        put("outcome", "submitted")
    }

    @Test
    fun `a turn the earlier message entered does not hide this one's start, nor stand for it`() {
        val id = "peer-" + Utf8Digest().of("$PROJECT_CHAT\u0000$REUSED").take(32)
        runBlocking {
            val turn = async { steer.takeNext(PROJECT_CHAT) }
            while (!steer.isListening(PROJECT_CHAT)) yield()
            steer.submitPeer(PROJECT_CHAT, id, WORDS)
            assertEquals(id, turn.await()?.id)
        }
        steer.recordReceipt(id, SteerDelivery.ENTERED)
        assertEquals("accepted", status())

        audit()

        assertEquals("delivered", status())
    }

    @Test
    fun `an older wake of the earlier message does not hide this one's start, nor stand for it`() {
        val local = "local_12345678-0000-0000-0000-000000000000"
        Files.createDirectories(chat)
        Files.writeString(account.resolve("$local.json"), "{}")
        val wake = Files.createDirectories(desktop.resolve("splice-wake")).resolve(Utf8Digest().of("$local:$REUSED"))
        Files.writeString(wake, """{"hash":"${Utf8Digest().of(WORDS)}","uuid":"old","status":"submitted"}""")
        val old = started("old", "1970-01-01T00:00:00.500Z")
        Files.writeString(chat.resolve("audit.jsonl"), old)
        assertEquals("accepted", status())

        audit(before = old)

        assertEquals("delivered", status())
    }
}
