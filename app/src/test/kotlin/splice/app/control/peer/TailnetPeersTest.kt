// Peers on the tailnet (docs/peers.md, "Message a session on another machine"), both halves as the daemon mounts them,
// over a real peer store, session registry, helper record and outbox log. The stand-ins are the inbox of the Claude
// Code session a message reaches here, and the other machine a send to `<peer>@<machine>` is posted to.
//
// Receiving: a message the share listener admitted from build-box reaches the session as from `<from>@build-box`, or
// `shell@build-box` with no `from`, with no reply socket of its own; its text, `from` and target are checked as a local
// send's are; and the list another machine reads names sessions and never a socket, key, pid or webhook.
// Sending: a peer's send to `<peer>@<machine>` goes to that machine with `from` the peer's own name, never the
// request's, only when the peer's sendTo allows the whole address, and that machine's answer is the caller's.
//
// Sessions on the owner's other machines, as if local (Dec 21, 2026): GET /api/peers lists them under their plain
// names, as `<name>@<machine>` only on a collision, and the share listener's list never holds them; a plain name nothing
// here answers to goes to the one machine that has it, several are a 409 with the addresses to choose from, none is the
// 404 it was; the session here sees a sender by its plain name unless one here has it, and a reply by that name goes
// back to the sender's machine.
//
// Plain Claude Code sessions (Dec 21, 2026, door-network decision 8's addendum): the share listener's list holds each
// live registry session with a socket of its own that no peer or seat row stands for, by its session name and id and
// nothing else, so the old pin that the list carries no `sessionId` is rewritten; such a session elsewhere is listed by
// its name, spaces and all, and sent to by its id; a message from one, `from` its name with `fromSession` its id, is
// shown by that name and a reply by it goes back to that id; a `fromSession` that is no id, or a name an envelope
// cannot carry, is refused.
package splice.app.control.peer

import io.ktor.client.HttpClient
import io.ktor.client.request.get
import io.ktor.client.request.header
import io.ktor.client.request.post
import io.ktor.client.request.setBody
import io.ktor.client.statement.bodyAsText
import io.ktor.http.ContentType
import io.ktor.http.HttpHeaders
import io.ktor.http.contentType
import io.ktor.server.routing.routing
import io.ktor.server.testing.testApplication
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.put
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertInstanceOf
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import splice.app.control.api.ControlAudit
import splice.app.control.mount.ControlGuard
import splice.core.config.Knob
import splice.core.failure.HeadVoice
import splice.core.util.EnvReader
import splice.core.util.JsonScalars
import splice.core.util.LogSink
import splice.head.admission.AdmissionErrorBody
import splice.http.ingress.HeapIngress
import splice.sessions.peer.helper.HelperFile
import splice.sessions.peer.helper.HelperFiles
import splice.sessions.peer.helper.PeerStateFiles
import splice.sessions.peer.store.DeliveryStatus
import splice.sessions.peer.store.PeerOutbox
import splice.sessions.peer.store.PeerRegistration
import splice.sessions.peer.store.PeerRequest
import splice.sessions.peer.store.PeerSender
import splice.sessions.peer.store.PeerStore
import splice.sessions.peer.store.SendOutcome
import splice.sessions.peercontrol.PeerParts
import splice.sessions.peercontrol.PeerServiceSource
import splice.sessions.peercontrol.PeerServices
import splice.sessions.peercontrol.TailnetPeerSends
import splice.sessions.peerhost.PeerMailbox
import splice.sessions.peerhost.PeerPlaces
import splice.sessions.peerhost.PeerSupervisor
import splice.sessions.registry.RouteOfPid
import splice.sessions.registry.SessionRecord
import splice.sessions.registry.SessionRegistry
import splice.sessions.registry.SessionRoute
import splice.sessions.testing.PeerHostFixture
import splice.sessions.testing.SessionVerbs
import splice.share.client.PeerDestination
import splice.share.client.PeerDestinations
import splice.share.client.RemotePeer
import splice.share.client.TailnetPeerReply
import splice.share.server.SharePeerAnswer
import splice.share.server.TailnetIdentity
import splice.share.server.TailscaleCommand
import splice.share.server.TailscaleReply
import splice.storage.config.MgmtKey
import splice.storage.config.StatePaths
import splice.upstream.codemode.ProcessDispatchers
import splice.upstream.memory.JvmHeap
import java.nio.file.Files
import java.nio.file.Path
import java.util.concurrent.ConcurrentLinkedQueue

private const val PEER = "harbor"
private const val SEAT = "0a8e7c2b-5d14-4f3a-9b61-2c7e8d9f0a1b"
private const val SEAT_NAME = "walk-a"
private const val MACHINE = "build-box"
private const val DESK = "desk"
private const val REMOTE_SEAT = "walk-b"
private const val DESKTOP_NAME = "can we please check the storage"
private const val DESKTOP_ID = "5b7e19c4-2d8a-4f61-a3e0-9c4d7b2e8f15"

/** One frame the session here took: the text it shows, who it is from, and where a reply or receipt would go. */
private data class Taken(val text: String, val fromName: String, val frameFrom: String?, val replyFrom: String?)

/** The inbox of the Claude Code session messages reach here: the one stand-in on the receiving side. */
private class SessionHere : PeerOutbox {
    val taken = ConcurrentLinkedQueue<Taken>()

    override suspend fun send(target: SessionRecord, text: String, sender: PeerSender, msgId: String?): SendOutcome {
        taken += Taken(text, sender.name, sender.frameFrom, sender.replyFrom)
        return SendOutcome.Submitted(msgId ?: "m-${taken.size}")
    }

    override suspend fun receipt(
        toAddress: String,
        origMsgId: String,
        status: DeliveryStatus,
        detail: String?,
        sender: PeerSender,
    ): Boolean = false
}

/** The other machines: what they were posted, what they answer, and the sessions they list. Tailscale is not asked
 *  here: this machine is `laptop` by its OS name alone. */
private class OtherMachine(
    private val reply: TailnetPeerReply,
    sessions: List<RemotePeer> = emptyList(),
) : TailnetPeerSends {
    val posted = ConcurrentLinkedQueue<Pair<String, JsonObject>>()
    private val listed = ConcurrentLinkedQueue(sessions)
    private val destinations =
        PeerDestinations(TailnetIdentity(TailscaleCommand { TailscaleReply.Failed("no Tailscale here") }), "laptop")

    override suspend fun destination(to: String): PeerDestination = destinations.route(to)

    override suspend fun send(machine: String, body: JsonObject): TailnetPeerReply {
        posted += machine to body
        return reply
    }

    override suspend fun directory(): List<RemotePeer> = listed.toList()

    override suspend fun remote(query: String): List<RemotePeer> = listed.filter { it.answers(query) }

    override fun heard(peer: RemotePeer) {
        if (listed.none { it.key == peer.key }) listed += peer
    }
}

class TailnetPeersTest {
    private val log = LogSink { }
    private val accepted = TailnetPeerReply.Answered(
        202,
        buildJsonObject {
            put("msgId", "remote-1")
            put("status", "accepted")
        },
    )

    // ---- receiving: the share listener's messages, delivered here ----

    @Test
    fun `a message from build-box reaches the session as from-at-machine, with no reply socket`(@TempDir dir: Path) {
        val (mount, session) = mounted(dir)
        val answer = received(mount, """{"from":"$PEER","to":"$SEAT_NAME","text":"are you done?"}""")
        assertEquals(202, answer.status, "${answer.body}")
        assertEquals(SEAT, JsonScalars.str(answer.body["to"] as? JsonObject, "sessionId"))
        assertEquals(listOf(Taken("are you done?", "$PEER@$MACHINE", null, null)), session.taken.toList())
    }

    @Test
    fun `a message with no from is from the machine's shell`(@TempDir dir: Path) {
        val (mount, session) = mounted(dir)
        val answer = received(mount, """{"to":"$SEAT_NAME","text":"build is green"}""")
        assertEquals(202, answer.status, "${answer.body}")
        assertEquals("shell@$MACHINE", session.taken.single().fromName)
    }

    @Test
    fun `a from that is not a peer name, a blank or oversized text, and an unknown target are refused`(
        @TempDir dir: Path,
    ) {
        val (mount, session) = mounted(dir)
        val big = "x".repeat(32_769)
        val refused = mapOf(
            """{"from":"Harbor <ops>","to":"$SEAT_NAME","text":"hi"}""" to 400,
            """{"from":7,"to":"$SEAT_NAME","text":"hi"}""" to 400,
            """{"to":"$SEAT_NAME","text":"  "}""" to 400,
            """{"to":"$SEAT_NAME","text":"$big"}""" to 413,
            """{"to":"nobody-here","text":"hi"}""" to 404,
            """{"text":"hi"}""" to 400,
        )
        for ((body, status) in refused) {
            val answer = received(mount, body)
            assertEquals(status, answer.status, "${body.take(80)}: ${answer.body}")
            assertTrue(JsonScalars.str(answer.body, "error") != null, "${answer.body}")
        }
        assertTrue(session.taken.isEmpty(), "nothing refused reached the session")
    }

    @Test
    fun `a repeat under one id is answered again and shown once`(@TempDir dir: Path) {
        val (mount, session) = mounted(dir)
        val body = """{"from":"$PEER","to":"$SEAT_NAME","text":"once","id":"tell-9"}"""
        val first = received(mount, body)
        val again = received(mount, body)
        val other = received(mount, """{"from":"$PEER","to":"$SEAT_NAME","text":"another","id":"tell-9"}""")
        assertEquals(202, first.status, "${first.body}")
        assertEquals(200, again.status, "${again.body}")
        assertEquals("true", JsonScalars.str(again.body, "repeat"), "${again.body}")
        assertEquals(409, other.status, "${other.body}")
        assertEquals(1, session.taken.size)
    }

    @Test
    fun `the list another machine reads names sessions and never a socket, key, pid, path or webhook`(
        @TempDir dir: Path,
    ) {
        val (mount, _) = mounted(dir)
        val answer = runBlocking { mount.sharePeers.list(MACHINE) }
        assertEquals(200, answer.status, "${answer.body}")
        val peers = (answer.body["peers"] as JsonArray).map { it.jsonObject }
        assertEquals(listOf(PEER, SEAT_NAME), peers.map { JsonScalars.str(it, "name") })
        val allowed = setOf("name", "displayName", "seat", "alive", "transport")
        assertTrue(allowed.containsAll(peers.first().keys), "${peers.first()}")
        assertEquals(SEAT, JsonScalars.str(peers.last(), "sessionId"), "the plain session is named by its id")
        val text = answer.body.toString()
        listOf(".sock", "peer.key", "sendTo", "webhook", "pid", "inbox", dir.toString()).forEach {
            assertFalse(text.contains(it), "$it in $text")
        }
    }

    // ---- sending: a peer's send to <peer>@<machine> ----

    @Test
    fun `a send to peer-at-machine goes there as the peer itself, whatever the request says`(@TempDir dir: Path) {
        val other = OtherMachine(accepted)
        val sent = sent(dir, listOf("*"), other, """{"to":"$SEAT_NAME@$MACHINE","text":"hi","from":"mallory"}""")
        assertEquals(202, sent.status, "${sent.body}")
        assertEquals("remote-1", JsonScalars.str(sent.body, "msgId"))
        val (machine, posted) = other.posted.single()
        assertEquals(MACHINE, machine)
        assertEquals(PEER, JsonScalars.str(posted, "from"))
        assertEquals(SEAT_NAME, JsonScalars.str(posted, "to"))
        assertEquals("hi", JsonScalars.str(posted, "text"))
        assertTrue(sent.session.taken.isEmpty(), "nothing went to a session here")
    }

    @Test
    fun `a peer whose sendTo names the address may send there`(@TempDir dir: Path) {
        val other = OtherMachine(accepted)
        val sent = sent(dir, listOf("$SEAT_NAME@$MACHINE"), other, """{"to":"$SEAT_NAME@$MACHINE","text":"hi"}""")
        assertEquals(202, sent.status, "${sent.body}")
        assertEquals(1, other.posted.size)
    }

    @Test
    fun `a peer whose sendTo names only sessions here may not send to another machine`(@TempDir dir: Path) {
        val other = OtherMachine(accepted)
        val sent = sent(dir, listOf(SEAT_NAME), other, """{"to":"$SEAT_NAME@$MACHINE","text":"hi"}""")
        assertEquals(403, sent.status, "${sent.body}")
        assertTrue(JsonScalars.str(sent.body, "error").orEmpty().contains("sendTo"), "${sent.body}")
        assertTrue(other.posted.isEmpty())
    }

    @Test
    fun `the other machine's absence is the caller's 503`(@TempDir dir: Path) {
        val gone = OtherMachine(
            TailnetPeerReply.Unavailable(503, "$MACHINE can't be reached: nothing answered", sent = false),
        )
        val sent = sent(dir, listOf("*"), gone, """{"to":"$SEAT_NAME@$MACHINE","text":"hi"}""")
        assertEquals(503, sent.status, "${sent.body}")
        assertEquals("unavailable", JsonScalars.str(sent.body, "status"))
        assertEquals("$MACHINE can't be reached: nothing answered", JsonScalars.str(sent.body, "reason"))
    }

    @Test
    fun `the other machine's refusal is the caller's, status and body`(@TempDir dir: Path) {
        val missing = OtherMachine(TailnetPeerReply.Answered(404, buildJsonObject { put("error", "no session") }))
        val sent = sent(dir, listOf("*"), missing, """{"to":"walk-z@$MACHINE","text":"hi"}""")
        assertEquals(404, sent.status, "${sent.body}")
        assertEquals("no session", JsonScalars.str(sent.body, "error"))
    }

    @Test
    fun `peer at this machine is a local send`(@TempDir dir: Path) {
        val other = OtherMachine(accepted)
        val sent = sent(dir, listOf("*"), other, """{"to":"$SEAT_NAME@laptop","text":"here"}""")
        assertEquals(202, sent.status, "${sent.body}")
        assertEquals("here", sent.session.taken.single().text)
        assertTrue(other.posted.isEmpty())
    }

    @Test
    fun `a malformed address is refused and sent nowhere`(@TempDir dir: Path) {
        val other = OtherMachine(accepted)
        val sent = sent(dir, listOf("*"), other, """{"to":"a@b@c","text":"hi"}""")
        assertEquals(400, sent.status, "${sent.body}")
        assertTrue(other.posted.isEmpty())
        assertTrue(sent.session.taken.isEmpty())
    }

    // ---- the owner's other machines, as if local ----

    @Test
    fun `the list another machine reads never holds the sessions of other machines`(@TempDir dir: Path) {
        val other = OtherMachine(accepted, listOf(RemotePeer(REMOTE_SEAT, DESK), RemotePeer("gary", MACHINE)))
        val (mount, _) = mounted(dir, other = other)
        val answer = runBlocking { mount.sharePeers.list(MACHINE) }
        val names = (answer.body["peers"] as JsonArray).map { JsonScalars.str(it.jsonObject, "name") }
        assertEquals(listOf(PEER, SEAT_NAME), names, "only this machine's own sessions, so no list loops")
    }

    @Test
    fun `the peer list shows another machine's sessions by plain name, and a shared name with its machine`(
        @TempDir dir: Path,
    ) {
        val other = OtherMachine(
            accepted,
            listOf(
                RemotePeer(REMOTE_SEAT, DESK, transport = "native"),
                RemotePeer(PEER, DESK, transport = "helper"),
                RemotePeer("gary", DESK, alive = false),
                RemotePeer("gary", MACHINE),
            ),
        )
        val body = managed(dir, other) { client, key, _ ->
            client.get("/api/peers") { header(HttpHeaders.Authorization, "Bearer $key") }.bodyAsText()
        }
        val peers = (Json.parseToJsonElement(body).jsonObject["peers"] as JsonArray).map { it.jsonObject }
        val names = peers.map { JsonScalars.str(it, "name") }
        assertEquals(listOf(PEER, REMOTE_SEAT, "$PEER@$DESK", "gary@$DESK", "gary@$MACHINE"), names)
        val remote = peers.single { JsonScalars.str(it, "name") == REMOTE_SEAT }
        assertEquals(DESK, JsonScalars.str(remote, "machine"))
        listOf("socket", "pid", "sendTo", "webhook", "inbox").forEach { assertFalse(remote.containsKey(it), "$remote") }
        val lines = mutableListOf<String>()
        lines += SessionVerbs().peerList(Json.parseToJsonElement(body).jsonObject)
        assertEquals("$REMOTE_SEAT (id: $REMOTE_SEAT · transport: native)  alive", lines[1])
        assertFalse(lines[1].contains(DESK), "the line a person reads needs no machine: ${lines[1]}")
    }

    @Test
    fun `a plain name nothing here answers to goes to the one machine that has it`(@TempDir dir: Path) {
        val other = OtherMachine(accepted, listOf(RemotePeer(REMOTE_SEAT, DESK)))
        val sent = sent(dir, listOf("*"), other, """{"to":"$REMOTE_SEAT","text":"is the build green?"}""")
        assertEquals(202, sent.status, "${sent.body}")
        val (machine, posted) = other.posted.single()
        assertEquals(DESK, machine)
        assertEquals(REMOTE_SEAT, JsonScalars.str(posted, "to"))
        assertEquals(PEER, JsonScalars.str(posted, "from"))
        assertTrue(sent.session.taken.isEmpty())
    }

    @Test
    fun `a plain name a session here answers to stays here, whatever another machine runs`(@TempDir dir: Path) {
        val other = OtherMachine(accepted, listOf(RemotePeer(SEAT_NAME, DESK)))
        val sent = sent(dir, listOf("*"), other, """{"to":"$SEAT_NAME","text":"here first"}""")
        assertEquals(202, sent.status, "${sent.body}")
        assertEquals("here first", sent.session.taken.single().text)
        assertTrue(other.posted.isEmpty())
    }

    @Test
    fun `a plain name on two machines is refused with each address to choose from`(@TempDir dir: Path) {
        val other = OtherMachine(accepted, listOf(RemotePeer(REMOTE_SEAT, DESK), RemotePeer(REMOTE_SEAT, MACHINE)))
        val sent = sent(dir, listOf("*"), other, """{"to":"$REMOTE_SEAT","text":"which one?"}""")
        assertEquals(409, sent.status, "${sent.body}")
        val choices = (sent.body["choices"] as JsonArray).map { JsonScalars.str(it) }
        assertEquals(listOf("$REMOTE_SEAT@$MACHINE", "$REMOTE_SEAT@$DESK"), choices)
        assertTrue(JsonScalars.str(sent.body, "error").orEmpty().contains("$REMOTE_SEAT@$DESK"), "${sent.body}")
        assertTrue(other.posted.isEmpty())
    }

    @Test
    fun `a plain name no machine has is the 404 it always was`(@TempDir dir: Path) {
        val other = OtherMachine(accepted, listOf(RemotePeer(REMOTE_SEAT, DESK)))
        val sent = sent(dir, listOf("*"), other, """{"to":"nobody-anywhere","text":"hi"}""")
        assertEquals(404, sent.status, "${sent.body}")
        assertTrue(other.posted.isEmpty())
    }

    @Test
    fun `a sendTo naming the plain name reaches it on another machine, and one naming others does not`(
        @TempDir dir: Path,
    ) {
        val reached = OtherMachine(accepted, listOf(RemotePeer(REMOTE_SEAT, DESK)))
        listOf("a", "b").forEach { Files.createDirectories(dir.resolve(it)) }
        val allowed = sent(dir.resolve("a"), listOf(REMOTE_SEAT), reached, """{"to":"$REMOTE_SEAT","text":"hi"}""")
        assertEquals(202, allowed.status, "${allowed.body}")
        val outside = OtherMachine(accepted, listOf(RemotePeer(REMOTE_SEAT, DESK)))
        val refused = sent(dir.resolve("b"), listOf(SEAT_NAME), outside, """{"to":"$REMOTE_SEAT","text":"hi"}""")
        assertEquals(403, refused.status, "${refused.body}")
        assertTrue(outside.posted.isEmpty())
    }

    @Test
    fun `a sender from another machine is shown by its plain name, as if it ran here`(@TempDir dir: Path) {
        val (mount, session) = mounted(dir)
        val answer = received(mount, """{"from":"gary","to":"$SEAT_NAME","text":"green"}""")
        assertEquals(202, answer.status, "${answer.body}")
        assertEquals("gary", session.taken.single().fromName)
    }

    @Test
    fun `a reply by the plain name it was shown goes back to the sender's machine`(@TempDir dir: Path) {
        val other = OtherMachine(accepted)
        val replied = managed(dir, other) { client, _, mount ->
            val from = Json.parseToJsonElement("""{"from":"gary","to":"$SEAT_NAME","text":"build is green"}""")
            val got = mount.sharePeers.send(MACHINE, from.jsonObject)
            assertEquals(202, got.status, "${got.body}")
            send(client, peerKey(dir), """{"to":"gary","text":"thanks"}""").first
        }
        assertEquals(202, replied)
        val (machine, posted) = other.posted.single()
        assertEquals(MACHINE, machine)
        assertEquals("gary", JsonScalars.str(posted, "to"))
        assertEquals(PEER, JsonScalars.str(posted, "from"))
    }

    @Test
    fun `a shell asks where a plain name is and is told its machine`(@TempDir dir: Path) {
        val other = OtherMachine(accepted, listOf(RemotePeer(REMOTE_SEAT, DESK)))
        val body = managed(dir, other) { client, key, _ ->
            client.post("/api/peers/locate") {
                header(HttpHeaders.Authorization, "Bearer $key")
                contentType(ContentType.Application.Json)
                setBody("""{"to":"$REMOTE_SEAT"}""")
            }.bodyAsText()
        }
        val where = Json.parseToJsonElement(body).jsonObject
        assertEquals("machine", JsonScalars.str(where, "where"), body)
        assertEquals(REMOTE_SEAT, JsonScalars.str(where, "peer"))
        assertEquals(DESK, JsonScalars.str(where, "machine"))
    }

    // ---- plain Claude Code sessions ----

    @Test
    fun `the list another machine reads holds each live plain session by name and id, never a dead one or a stand-in`(
        @TempDir dir: Path,
    ) {
        val (mount, _) = mounted(dir)
        val sessions = dir.resolve("sessions")
        val pid = ProcessHandle.current().pid()
        val socks = dir.resolve("cc-socks")
        val desktopSocket = socks.resolve("d.sock")
        // Named past any real pid, so none of them is the file the seat registered here has.
        Files.writeString(sessions.resolve("5000001.json"), plain(pid, DESKTOP_ID, DESKTOP_NAME, desktopSocket))
        Files.writeString(
            sessions.resolve("5000002.json"),
            plain(0L, "9f1e2d3c-0000", "ended", socks.resolve("e.sock")),
        )
        Files.writeString(sessions.resolve("5000003.json"), plain(pid, "7a6b5c4d-0000", "no inbox", socket = null))
        val standIn = buildJsonObject {
            put("pid", pid)
            put("sessionId", "3c2b1a09-0000")
            put("name", "gary")
            put("messagingSocketPath", dir.resolve("run/stand-in.sock").toString())
            put("spliceStandIn", DESK)
        }
        Files.writeString(sessions.resolve("5000004.json"), standIn.toString())
        val answer = runBlocking { mount.sharePeers.list(MACHINE) }
        val rows = (answer.body["peers"] as JsonArray).map { it.jsonObject }
            .filter { JsonScalars.str(it, "source") == "session" }
        assertEquals(setOf(SEAT_NAME, DESKTOP_NAME), rows.mapNotNull { JsonScalars.str(it, "name") }.toSet())
        val desktop = rows.single { JsonScalars.str(it, "name") == DESKTOP_NAME }
        assertEquals(setOf("name", "sessionId", "alive", "transport", "source"), desktop.keys)
        assertEquals(DESKTOP_ID, JsonScalars.str(desktop, "sessionId"))
        assertEquals("native", JsonScalars.str(desktop, "transport"))
        assertEquals("true", JsonScalars.str(desktop, "alive"))
        val text = answer.body.toString()
        listOf("cc-socks", "stand-in", "/home/someone", "claude-desktop", "ended", "no inbox").forEach {
            assertFalse(text.contains(it), "$it in $text")
        }
    }

    @Test
    fun `a plain session a peer or seat row stands for, or one its id or socket does not name alone, is not listed`(
        @TempDir dir: Path,
    ) {
        val sessions = Files.createDirectories(dir.resolve("sessions"))
        val pid = ProcessHandle.current().pid()
        val socks = dir.resolve("cc-socks")
        val records = listOf(
            plain(pid, DESKTOP_ID, DESKTOP_NAME, socks.resolve("d.sock")),
            plain(pid, "1a2b3c4d-seat", "seated one", socks.resolve("s.sock")),
            plain(pid, "2b3c4d5e-owner", "owned one", socks.resolve("o.sock")),
            plain(pid, "4d5e6f70-none", null, socks.resolve("u.sock")),
            plain(pid, "5e6f7081-quote", "a \"quoted\" <name>", socks.resolve("q.sock")),
            plain(pid, "6f708192-twin", "twin a", socks.resolve("t.sock")),
            plain(pid, "708192a3-twin", "twin b", socks.resolve("t.sock")),
            plain(pid, "abc", "short id", socks.resolve("x.sock")),
        )
        records.forEachIndexed { at, body -> Files.writeString(sessions.resolve("${at + 1}.json"), body) }
        val registry = SessionRegistry(sessions, RouteOfPid { SessionRoute.Unknown })
        val shown = listOf(
            buildJsonObject {
                put("name", "walk-c")
                put("sessionId", "1a2b3c4d-seat")
            },
            buildJsonObject {
                put("name", PEER)
                put("socket", socks.resolve("o.sock").toString())
            },
        )
        val names = PeerHostFixture.sessionRows(registry, shown).mapNotNull { JsonScalars.str(it, "name") }.toSet()
        assertEquals(setOf(DESKTOP_NAME, "4d5e6f70", "5e6f7081"), names, "a name that cannot be shown is its short id")
    }

    @Test
    fun `a plain session on another machine is listed by its name, spaces and all, and a twin by its short id`(
        @TempDir dir: Path,
    ) {
        val other = OtherMachine(
            accepted,
            listOf(
                RemotePeer(DESKTOP_NAME, DESK, transport = "native", sessionId = DESKTOP_ID),
                RemotePeer("fix the build", DESK, transport = "native", sessionId = "11112222-aaaa"),
                RemotePeer("fix the build", DESK, transport = "native", sessionId = "33334444-bbbb"),
            ),
        )
        val body = managed(dir, other) { client, key, _ ->
            client.get("/api/peers") { header(HttpHeaders.Authorization, "Bearer $key") }.bodyAsText()
        }
        val peers = (Json.parseToJsonElement(body).jsonObject["peers"] as JsonArray).map { it.jsonObject }
        val names = peers.map { JsonScalars.str(it, "name") }
        assertEquals(listOf(PEER, DESKTOP_NAME, "11112222@$DESK", "33334444@$DESK"), names)
        val lines = mutableListOf<String>()
        lines += SessionVerbs().peerList(Json.parseToJsonElement(body).jsonObject)
        assertTrue(lines[1].startsWith(DESKTOP_NAME), lines[1])
    }

    @Test
    fun `a send to a plain session elsewhere, by its name or its address, names its session id there`(
        @TempDir dir: Path,
    ) {
        val desktop = RemotePeer(DESKTOP_NAME, DESK, transport = "native", sessionId = DESKTOP_ID)
        val bodies = listOf(
            """{"to":"$DESKTOP_NAME","text":"how full is it?"}""",
            """{"to":"$DESKTOP_NAME@$DESK","text":"and now?"}""",
        )
        bodies.forEachIndexed { at, body ->
            val other = OtherMachine(accepted, listOf(desktop))
            val sent = sent(Files.createDirectories(dir.resolve("$at")), listOf("*"), other, body)
            assertEquals(202, sent.status, "$body: ${sent.body}")
            val (machine, posted) = other.posted.single()
            assertEquals(DESK, machine)
            assertEquals(DESKTOP_ID, JsonScalars.str(posted, "to"), body)
            assertEquals(PEER, JsonScalars.str(posted, "from"))
        }
    }

    @Test
    fun `a shell asks where a plain session is and is told the id to send to`(@TempDir dir: Path) {
        val other = OtherMachine(accepted, listOf(RemotePeer(DESKTOP_NAME, DESK, sessionId = DESKTOP_ID)))
        val body = managed(dir, other) { client, key, _ ->
            client.post("/api/peers/locate") {
                header(HttpHeaders.Authorization, "Bearer $key")
                contentType(ContentType.Application.Json)
                setBody("""{"to":"$DESKTOP_NAME"}""")
            }.bodyAsText()
        }
        val where = Json.parseToJsonElement(body).jsonObject
        assertEquals("machine", JsonScalars.str(where, "where"), body)
        assertEquals(DESKTOP_NAME, JsonScalars.str(where, "peer"))
        assertEquals(DESKTOP_ID, JsonScalars.str(where, "to"))
    }

    @Test
    fun `a plain session's message is shown by its name, and a reply by that name goes to its id`(@TempDir dir: Path) {
        val other = OtherMachine(accepted)
        val (mount, session) = mounted(dir, other = other)
        var replied: Int? = null
        testApplication {
            application { routing { mount.register(this) } }
            val from = """{"from":"$DESKTOP_NAME","fromSession":"$DESKTOP_ID","to":"$SEAT_NAME","text":"it is full"}"""
            val got = mount.sharePeers.send(MACHINE, Json.parseToJsonElement(from).jsonObject)
            assertEquals(202, got.status, "${got.body}")
            replied = send(client, peerKey(dir), """{"to":"$DESKTOP_NAME","text":"clear the cache"}""").first
        }
        assertEquals(DESKTOP_NAME, session.taken.single().fromName)
        assertEquals(202, replied)
        val (machine, posted) = other.posted.single()
        assertEquals(MACHINE, machine)
        assertEquals(DESKTOP_ID, JsonScalars.str(posted, "to"))
        assertEquals(PEER, JsonScalars.str(posted, "from"))
    }

    @Test
    fun `a plain session whose name one here has is shown with its machine`(@TempDir dir: Path) {
        val (mount, session) = mounted(dir)
        val body = """{"from":"$SEAT_NAME","fromSession":"$DESKTOP_ID","to":"$SEAT_NAME","text":"hi"}"""
        val answer = received(mount, body)
        assertEquals(202, answer.status, "${answer.body}")
        assertEquals("$SEAT_NAME@$MACHINE", session.taken.single().fromName)
    }

    @Test
    fun `a fromSession that is no session id, or a session name an envelope cannot carry, is refused`(
        @TempDir dir: Path,
    ) {
        val (mount, session) = mounted(dir)
        val id = """"fromSession":"$DESKTOP_ID""""
        val rest = """"to":"$SEAT_NAME","text":"hi""""
        val refused = listOf(
            """{"from":"a \"quoted\" name",$id,$rest}""",
            """{"from":"two\nlines",$id,$rest}""",
            """{"from":"<b>bold</b>",$id,$rest}""",
            """{"from":"me@laptop",$id,$rest}""",
            """{"from":"${"x".repeat(129)}",$id,$rest}""",
            """{"from":" padded",$id,$rest}""",
            """{$id,$rest}""",
            """{"from":"$DESKTOP_NAME","fromSession":"not an id",$rest}""",
            """{"from":"$DESKTOP_NAME","fromSession":7,$rest}""",
            """{"from":"$DESKTOP_NAME",$rest}""",
        )
        for (body in refused) {
            val answer = received(mount, body)
            assertEquals(400, answer.status, "${body.take(80)}: ${answer.body}")
        }
        assertTrue(session.taken.isEmpty(), "nothing refused reached the session")
    }

    // ---- the daemon's parts ----

    /** The peer routes over a store holding [PEER], whose helper runs, and a registry holding the session [SEAT]. */
    private fun mounted(
        dir: Path,
        sendTo: List<String> = listOf("*"),
        other: OtherMachine = OtherMachine(accepted),
    ): Pair<PeersMount, SessionHere> {
        val store = PeerStore(dir.resolve("settings"))
        runBlocking { store.register(PeerRequest(PEER, dir.toString(), sendTo), emptySet()) }
        val session = SessionHere()
        val mount = PeersMount(parts(dir, store, session), guard(dir, store), tailnet = other)
        return mount to session
    }

    /** [block]'s answer, run against the routes mounted over [PEER] (sendTo `*`) with [other] as the other machines,
     *  given a client, the management key and the mount. */
    private fun <T> managed(
        dir: Path,
        other: OtherMachine,
        block: suspend (HttpClient, String, PeersMount) -> T,
    ): T {
        val (mount, _) = mounted(dir, other = other)
        val key = MgmtKey(StatePaths(baseOverride = dir.resolve("control"))).get()
        var answer: T? = null
        testApplication {
            application { routing { mount.register(this) } }
            answer = block(client, key, mount)
        }
        return checkNotNull(answer)
    }

    /** [PEER]'s own key, as its registration wrote it. */
    private fun peerKey(dir: Path): String =
        Files.readString(dir.resolve("settings/peers/$PEER/peer.key")).trim()

    private fun received(mount: PeersMount, body: String): SharePeerAnswer =
        runBlocking { mount.sharePeers.send(MACHINE, Json.parseToJsonElement(body).jsonObject) }

    /** What one send by [PEER], registered with [sendTo] and mounted with [other] as the machine its tailnet sends
     *  reach, was answered, and the session here. */
    private data class Sent(val status: Int, val body: JsonObject, val session: SessionHere)

    private fun sent(dir: Path, sendTo: List<String>, other: OtherMachine, body: String): Sent {
        val store = PeerStore(dir.resolve("settings"))
        val registered = runBlocking { store.register(PeerRequest(PEER, dir.toString(), sendTo), emptySet()) }
        val keyFile = assertInstanceOf(PeerRegistration.Registered::class.java, registered).keyFile
        val key = Files.readString(keyFile).trim()
        val session = SessionHere()
        val mount = PeersMount(parts(dir, store, session), guard(dir, store), tailnet = other)
        var answer: Pair<Int, JsonObject>? = null
        testApplication {
            application { routing { mount.register(this) } }
            answer = send(client, key, body)
        }
        val (status, reply) = checkNotNull(answer)
        return Sent(status, reply, session)
    }

    private suspend fun send(client: HttpClient, key: String, body: String): Pair<Int, JsonObject> {
        val reply = client.post("/api/peers/self/send") {
            header(HttpHeaders.Authorization, "Bearer $key")
            contentType(ContentType.Application.Json)
            setBody(body)
        }
        return reply.status.value to Json.parseToJsonElement(reply.bodyAsText()).jsonObject
    }

    /** The routes' parts as the daemon wires them, with [inbox] where frames leave: [PEER]'s helper.json names this
     *  process as its running helper, and the session is the one registration in the sessions folder. */
    private fun parts(dir: Path, store: PeerStore, inbox: PeerOutbox): PeerParts {
        val state = dir.resolve("state")
        val sessions = Files.createDirectories(dir.resolve("sessions"))
        val pid = ProcessHandle.current().pid()
        Files.writeString(sessions.resolve("$pid.json"), registration(pid, dir.resolve("cc-socks/$pid.sock")))
        val helpers = HelperFiles()
        val me = helpers.self(now = 0L)
        val helper = HelperFile(me.pid, me.procStart, "$dir/run/$PEER.sock", me.startedAt, version = "test")
        helpers.write(PeerStateFiles(state, PEER), helper)
        val places = PeerPlaces(dir.resolve("settings"), state, listOf(sessions), runtimeDir = null)
        val supervisor = PeerSupervisor(store, places, EnvReader { null }, ProcessDispatchers().io(), log)
        val services = PeerServices(supervisor, PeerMailbox(store, state, log))
        val registry = SessionRegistry(sessions, RouteOfPid { SessionRoute.Unknown })
        return PeerParts(store, registry, inbox, PeerServiceSource { services }, log)
    }

    /** A plain Claude Code session's registration as Claude Desktop's Code tab writes one: [pid] 0 is one that ended,
     *  and a null [socket] one with no inbox. */
    private fun plain(pid: Long, sessionId: String, name: String?, socket: Path?): String = buildJsonObject {
        put("pid", pid)
        put("sessionId", sessionId)
        name?.let { put("name", it) }
        put("kind", "interactive")
        put("entrypoint", "claude-desktop")
        put("version", "2.1.310")
        put("peerProtocol", "1")
        put("cwd", "/home/someone/storage")
        socket?.let { put("messagingSocketPath", it.toString()) }
    }.toString()

    /** The session's registration as Claude Code writes one. */
    private fun registration(pid: Long, socket: Path): String = buildJsonObject {
        put("pid", pid)
        put("sessionId", SEAT)
        put("name", SEAT_NAME)
        put("kind", "interactive")
        put("version", "2.1.310")
        put("peerProtocol", 1)
        put("messagingSocketPath", socket.toString())
    }.toString()

    /** The guard ControlPlane builds, with [store]'s peers admitted at the peer door. */
    private fun guard(dir: Path, store: PeerStore) = ControlGuard(
        MgmtKey(StatePaths(baseOverride = dir.resolve("control"))),
        ControlAudit(log),
        log,
        HeapIngress(
            JvmHeap.budget,
            { Knob.MAX_REQUEST_BYTES.count().toInt() },
            AdmissionErrorBody(HeadVoice("splice", loginCommand = null)),
            readIdleMs = { Knob.INGRESS_READ_IDLE_MS.count() },
        ),
        peers = store,
    )
}
