// NEW: Dec 29, 2026: a Desktop Project chat marks its mail read, and the writer's receipt has to wait for the chat's
// helper. The mail is read from the moment the ack is taken: what happens to the chat's registration during the wait
// takes nothing back, and a letter that comes during it is neither read nor reported as delivered. A daemon that stops
// during it leaves the receipt to the next one, and of acks that meet, each tells of its own mail only. A receipt is
// owed until it went, to the writer of the letter that was read, even when a later letter has that one's id. The
// delivery and the receipt are the daemon's own; the stand-ins are the helpers and the writer's socket.
package splice.app.desktop

import io.ktor.client.HttpClient
import io.ktor.client.request.get
import io.ktor.client.request.header
import io.ktor.client.request.post
import io.ktor.client.request.setBody
import io.ktor.client.statement.bodyAsText
import io.ktor.http.ContentType
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpStatusCode
import io.ktor.http.contentType
import io.ktor.server.routing.get
import io.ktor.server.routing.post
import io.ktor.server.routing.routing
import io.ktor.server.testing.ApplicationTestBuilder
import io.ktor.server.testing.testApplication
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.cancel
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.yield
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonObject
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import splice.core.util.JsonScalars
import splice.core.util.LogSink
import splice.desktop.steer.DesktopPeerDirectDelivery
import splice.desktop.steer.RecoveredReceiptFactory
import splice.sessions.peer.store.DeliveryStatus
import splice.sessions.peer.store.PeerOutbox
import splice.sessions.peer.store.PeerRequest
import splice.sessions.peer.store.PeerSender
import splice.sessions.peer.store.PeerStore
import splice.sessions.peer.store.SendOutcome
import splice.sessions.peercontrol.PeerHelpers
import splice.sessions.peercontrol.PeerMail
import splice.sessions.peercontrol.PeerParts
import splice.sessions.peercontrol.PeerSelfRoutes
import splice.sessions.peercontrol.PeerServiceSource
import splice.sessions.peercontrol.PeerServices
import splice.sessions.peercontrol.RunningHelper
import splice.sessions.peercontrol.SentRecord
import splice.sessions.peerhost.PeerMailbox
import splice.sessions.registry.RouteOfPid
import splice.sessions.registry.SessionAvailability
import splice.sessions.registry.SessionClient
import splice.sessions.registry.SessionProcess
import splice.sessions.registry.SessionRecord
import splice.sessions.registry.SessionRegistry
import splice.sessions.registry.SessionRoute
import splice.sessions.registry.SessionStatus
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.StandardOpenOption
import java.util.concurrent.ConcurrentLinkedQueue
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger

private const val CHAT = "dp-0123456789abcdef0123456789ab"
private const val ACK = "/api/peers/self/inbox/ack"
private const val SENT = "/sent"
private const val WRITER = "gary"

// why: enough acks on the way at once that some of them meet between a read of the cursor and its move.
private const val MANY = 60L

// why: puts one send or receipt after another by more than the clock's step.
private const val LATER_MS = 1_000L

class DesktopInboxAckReceiptTest {
    @TempDir
    lateinit var dir: Path

    private val log = LogSink { }
    private val store by lazy { PeerStore(dir.resolve("settings")) }
    private val mail by lazy { PeerMailbox(store, dir.resolve("state"), log) }

    /** The writer's socket: each receipt it was sent, by the id of its letter, and the address each `delivered` one
     *  went to. While it is [away], none arrives, and each that was tried is in [missed]. */
    private val receipts = ConcurrentLinkedQueue<Pair<String, DeliveryStatus>>()
    private val addresses = ConcurrentLinkedQueue<String>()
    private val missed = ConcurrentLinkedQueue<String>()
    private val away = AtomicBoolean()
    private val writer = object : PeerOutbox {
        override suspend fun send(
            target: SessionRecord,
            text: String,
            sender: PeerSender,
            msgId: String?,
        ): SendOutcome = SendOutcome.Failed("this test sends nothing")

        override suspend fun receipt(
            toAddress: String,
            origMsgId: String,
            status: DeliveryStatus,
            detail: String?,
            sender: PeerSender,
        ): Boolean {
            if (away.get()) {
                missed += origMsgId
                return false
            }
            if (status == DeliveryStatus.DELIVERED) addresses += toAddress
            return receipts.add(origMsgId to status)
        }
    }

    /** What happens to the chat while its receipt waits. */
    private fun interface During {
        suspend fun happens()
    }

    private abstract class NamedHelpers : PeerHelpers {
        override suspend fun start(name: String): Long? = null

        override suspend fun stop(name: String) = Unit

        override fun reload(name: String) = Unit
    }

    private class ReadyHelpers : NamedHelpers() {
        override fun running(name: String) = RunningHelper(1L, "/run/x/$name.sock")
    }

    /** No helper runs, so a receipt waits for as long as this daemon does; [asked] is when the first one starts to. */
    private class AbsentHelpers(private val asked: CompletableDeferred<Unit>) : NamedHelpers() {
        override fun running(name: String): RunningHelper? {
            asked.complete(Unit)
            return null
        }
    }

    /** The writer's helper is not up, and [during] happens while a receipt waits for it. The chat's is. */
    private class WriterHelperMissing(private val during: During) : NamedHelpers() {
        private val asked = AtomicInteger()

        override fun running(name: String): RunningHelper? {
            if (name != WRITER) return RunningHelper(1L, "/run/x/$name.sock")
            if (asked.getAndIncrement() == 1) runBlocking { during.happens() }
            return null
        }
    }

    /** The mailbox as an ack finds it when [other] gets in just before the ack moves the read cursor. */
    private class Overtaken(private val inner: PeerMail, private val other: During) : PeerMail by inner {
        private val happened = AtomicBoolean()

        override fun ack(name: String, through: Long) = run {
            if (happened.compareAndSet(false, true)) runBlocking { other.happens() }
            inner.ack(name, through)
        }
    }

    /** One run of the daemon over this test's files: what an earlier run held in memory, it does not know. */
    private inner class Daemon(helpers: PeerHelpers, other: During? = null) {
        val store = PeerStore(dir.resolve("settings"))
        private val mail = PeerMailbox(store, dir.resolve("state"), log)

        // One for the whole run: [Overtaken] remembers that [other] happened, and an ack that is itself the other one
        // must find that, or each starts the next until no thread is left for any test.
        private val services = PeerServices(helpers, if (other == null) mail else Overtaken(mail, other))
        private val receiving = PeerParts(
            store,
            SessionRegistry(dir.resolve("sessions"), RouteOfPid { SessionRoute.Unknown }),
            writer,
            PeerServiceSource { services },
            log,
        )
        val delivery = DesktopPeerDirectDelivery(
            steer = { null },
            mail = { mail },
            log = log,
            store = store,
            receiptFor = RecoveredReceiptFactory { peer, id, sender, address ->
                receiving.desktopReceipt(peer, id, sender, address)
            },
        )
        private val own = PeerSelfRoutes(receiving.copy(desktopDelivery = delivery))

        fun mount(test: ApplicationTestBuilder, path: String = ACK) = test.application {
            routing {
                post(path) { own.ack(call, principal(call.request.headers[HttpHeaders.Authorization])) }
                get("$path$SENT/{msgId}") {
                    own.sent(call, principal(call.request.headers[HttpHeaders.Authorization]))
                }
            }
        }

        private fun principal(key: String?) = checkNotNull(store.principal(key))
    }

    /** The chat's helper is not up when the receipt first asks for it, and is when it asks again. */
    private class LateHelper(private val during: During) : NamedHelpers() {
        private val asked = AtomicInteger()

        override fun running(name: String): RunningHelper? {
            val before = asked.getAndIncrement()
            if (before == 1) runBlocking { during.happens() }
            return if (before == 0) null else RunningHelper(1L, "/run/x/chat.sock")
        }
    }

    private fun letter(seq: Long, id: String, from: String = WRITER, address: String = "uds:/run/x/gary.sock") {
        val row = buildJsonObject {
            put("seq", seq)
            put("at", 1_000L + seq)
            put("kind", "message")
            put("id", id)
            put("auth", "token")
            putJsonObject("from") {
                put("name", from)
                put("claimedName", from)
                put("check", "registered")
                put("address", address)
            }
            put("text", "are you there?")
        }
        val journal = Files.createDirectories(dir.resolve("state/peers/$CHAT")).resolve("journal.jsonl")
        Files.writeString(journal, "$row\n", StandardOpenOption.CREATE, StandardOpenOption.APPEND)
    }

    private suspend fun register() {
        store.register(PeerRequest(CHAT, dir.toString(), listOf("*")), emptySet())
    }

    private fun parts(during: During): PeerParts {
        val registry = SessionRegistry(dir.resolve("sessions"), RouteOfPid { SessionRoute.Unknown })
        val services = PeerServices(LateHelper(during), mail)
        val receiving = PeerParts(store, registry, writer, PeerServiceSource { services }, log)
        val delivery = DesktopPeerDirectDelivery(
            steer = { null },
            mail = { mail },
            log = log,
            store = store,
            receiptFor = RecoveredReceiptFactory { peer, id, sender, address ->
                receiving.desktopReceipt(peer, id, sender, address)
            },
        )
        return receiving.copy(desktopDelivery = delivery)
    }

    private fun key(name: String) = "Bearer " + Files.readString(store.keyFile(name)).trim()

    private suspend fun ack(client: HttpClient, through: Long, path: String = ACK): HttpStatusCode =
        client.post(path) {
            header(HttpHeaders.Authorization, key(CHAT))
            contentType(ContentType.Application.Json)
            setBody("""{"through":$through}""")
        }.status

    /** The writer is a peer here, whose send of [id] to the chat, or to [to], was accepted at [at]. */
    private suspend fun writerSent(id: String, at: Long = System.currentTimeMillis(), to: String = CHAT) {
        store.register(PeerRequest(WRITER, dir.toString(), listOf("*")), emptySet())
        val chat = SessionRecord(
            null,
            to,
            SessionStatus(),
            SessionRoute.Unknown,
            SessionAvailability.LIVE,
            SessionProcess(null, null, null, null, null),
            SessionClient(null, null),
        )
        PeerMailbox(store, dir.resolve("state"), log) { at }
            .recordSend(WRITER, SentRecord(id, chat, 1, SendOutcome.Submitted(id)))
    }

    /** What the writer reads of its send of [id]: the word for how far it got. */
    private suspend fun status(client: HttpClient, id: String): String? {
        val answer = client.get("$ACK$SENT/$id") { header(HttpHeaders.Authorization, key(WRITER)) }.bodyAsText()
        return JsonScalars.str(Json.parseToJsonElement(answer).jsonObject, "status")
    }

    /** The chat acknowledges its mail up to [through], and the daemon stops while the first receipt waits. */
    private fun stoppedBeforeReceipts(through: Long) {
        val asked = CompletableDeferred<Unit>()
        val requests = CoroutineScope(Dispatchers.IO)
        testApplication {
            val stops = Daemon(AbsentHelpers(asked))
            stops.mount(this)
            startApplication()
            requests.async { ack(client, through) }
            asked.await()
            requests.cancel()
            stops.delivery.close()
        }
        assertEquals(0, receipts.size)
    }

    /** The writer's helper kept a `delivered` receipt at [at]; it names its letter by [id] alone. */
    private fun writerGotReceipt(id: String, at: Long) {
        val row = """{"seq":1,"at":$at,"kind":"receipt","origMsgId":"$id","status":"delivered"}"""
        Files.writeString(dir.resolve("state/peers/$WRITER/journal.jsonl"), "$row\n")
    }

    /** Both files of the chat's journal have rolled since: neither holds a letter from before, and the oldest row is
     *  from [at]. */
    private fun journalRolledTwice(at: Long = 1_100L) {
        val chat = dir.resolve("state/peers/$CHAT")
        Files.delete(chat.resolve("journal.jsonl"))
        Files.writeString(chat.resolve("journal.1.jsonl"), """{"seq":100,"at":$at,"kind":"webhook"}""" + "\n")
    }

    /** Waits until the writer's socket has [count] receipts and each one sent is recorded on disk, which comes just after:
     *  a test that ended between the two would have its folder deleted while the record is written. */
    private suspend fun receiptsReach(count: Int) = withTimeout(5_000L) {
        while (receipts.size < count || mail.acknowledged(CHAT).any { !it.told }) yield()
    }

    /** The answer to an ack through [through], with [during] happening while the first receipt waits. */
    private fun acked(through: Long, during: During): Pair<HttpStatusCode, String> {
        var answer: Pair<HttpStatusCode, String>? = null
        testApplication {
            register()
            letter(1L, "first")
            val key = Files.readString(store.keyFile(CHAT)).trim()
            val own = PeerSelfRoutes(parts(during))
            application {
                routing {
                    post(ACK) {
                        val peer = checkNotNull(store.principal(call.request.headers[HttpHeaders.Authorization]))
                        own.ack(call, peer)
                    }
                }
            }
            val reply = client.post(ACK) {
                header(HttpHeaders.Authorization, "Bearer $key")
                contentType(ContentType.Application.Json)
                setBody("""{"through":$through}""")
            }
            answer = reply.status to reply.bodyAsText()
        }
        return checkNotNull(answer)
    }

    @Test
    fun `mail reported as delivered is read, also when the chat was registered anew before its receipt went`() {
        val answer = acked(through = 1L) {
            store.revoke(CHAT)
            register()
        }

        assertEquals(HttpStatusCode.OK to """{"read":1}""", answer)
        assertEquals(listOf("first" to DeliveryStatus.DELIVERED), receipts.toList())
        assertEquals(1L, mail.readCursor(CHAT))
    }

    @Test
    fun `mail reported as delivered is read, also when the chat's key was rotated before its receipt went`() {
        val answer = acked(through = 1L) { store.rotate(CHAT) }

        assertEquals(HttpStatusCode.OK to """{"read":1}""", answer)
        assertEquals(listOf("first" to DeliveryStatus.DELIVERED), receipts.toList())
        assertEquals(1L, mail.readCursor(CHAT))
    }

    @Test
    fun `a letter that comes while the receipt waits stays unread and is not reported as delivered`() {
        val answer = acked(through = 99L) { letter(2L, "second") }

        assertEquals(HttpStatusCode.OK to """{"read":1}""", answer)
        assertEquals(listOf("first" to DeliveryStatus.DELIVERED), receipts.toList())
        assertEquals(1L, mail.counts(CHAT).unread)
    }

    @Test
    fun `a receipt that still waited when the daemon stopped is sent by the next one, once`() {
        runBlocking { register() }
        letter(1L, "first")
        letter(2L, "second")
        stoppedBeforeReceipts(through = 2L)

        val told = listOf("first" to DeliveryStatus.DELIVERED, "second" to DeliveryStatus.DELIVERED)
        Daemon(ReadyHelpers()).delivery.use { next ->
            next.startRecovery()
            runBlocking { receiptsReach(2) }
        }
        assertEquals(told, receipts.toList())
        assertEquals(0L, mail.counts(CHAT).unread)

        letter(3L, "third")
        val later = Daemon(ReadyHelpers())
        later.delivery.use {
            it.startRecovery()
            testApplication {
                later.mount(this)
                assertEquals(HttpStatusCode.OK, ack(client, 3L))
            }
        }
        assertEquals(1, receipts.count { it.first == "first" }, "$receipts")
        // The third was still unread when recovery looked, so its writer may first have been told that it is held.
        assertEquals(1, receipts.count { it == "third" to DeliveryStatus.DELIVERED }, "$receipts")
    }

    @Test
    fun `the writer reads that its letter was acknowledged while its receipt still waits`() {
        val asked = CompletableDeferred<Unit>()
        val requests = CoroutineScope(Dispatchers.IO)
        testApplication {
            register()
            letter(1L, "first")
            writerSent("first")
            val daemon = Daemon(AbsentHelpers(asked))
            daemon.mount(this)
            startApplication()
            suspend fun status() = Json.parseToJsonElement(
                client.get("$ACK$SENT/first") { header(HttpHeaders.Authorization, key(WRITER)) }.bodyAsText(),
            ).jsonObject

            assertEquals("accepted", JsonScalars.str(status(), "status"))
            requests.async { ack(client, 1L) }
            asked.await()
            val acknowledged = status()

            assertEquals("delivered", JsonScalars.str(acknowledged, "status"), "$acknowledged")
            assertEquals("inbox", JsonScalars.str(acknowledged["receipt"]?.jsonObject, "source"), "$acknowledged")
            requests.cancel()
            daemon.delivery.close()
        }
    }

    @Test
    fun `of two acks that meet, each tells the writers of the mail it moved past`() {
        for ((round, acks) in listOf(2L to 1L, 1L to 2L).withIndex()) {
            val (outer, inner) = acks
            val at = round * 2L
            receipts.clear()
            testApplication {
                register()
                letter(at + 1L, "a$at")
                letter(at + 2L, "b$at")
                val daemon = Daemon(ReadyHelpers()) { ack(client, at + inner) }
                daemon.mount(this)

                assertEquals(HttpStatusCode.OK, ack(client, at + outer))
                daemon.delivery.close()
            }

            assertEquals(listOf("a$at", "b$at"), receipts.map { it.first }.sorted())
            assertEquals(at + 2L, mail.readCursor(CHAT))
        }
    }

    @Test
    fun `an ack does not tell of a letter whose command started just before it`() {
        testApplication {
            register()
            letter(1L, "first")
            letter(2L, "second")
            val daemon = Daemon(ReadyHelpers()) { mail.ackMessage(CHAT, "first") }
            daemon.mount(this)

            assertEquals(HttpStatusCode.OK, ack(client, 2L))
            daemon.delivery.close()
        }

        assertEquals(listOf("second" to DeliveryStatus.DELIVERED), receipts.toList())
    }

    @Test
    fun `acks that come at once to two daemons tell of each letter once`() {
        val ids = (1L..MANY).map { "letter-$it" }
        testApplication {
            register()
            val daemons = listOf("$ACK/old", "$ACK/new").associateWith { Daemon(ReadyHelpers()) }
            ids.forEachIndexed { n, id -> letter(n + 1L, id) }
            daemons.forEach { (path, daemon) -> daemon.mount(this, path) }
            startApplication()
            coroutineScope {
                (1L..MANY).map { seq ->
                    val path = daemons.keys.elementAt((seq % 2L).toInt())
                    async(Dispatchers.IO) { assertEquals(HttpStatusCode.OK, ack(client, seq, path)) }
                }.awaitAll()
            }
            daemons.values.forEach { it.delivery.close() }
        }

        assertEquals(ids.sorted(), receipts.map { it.first }.sorted())
        assertEquals(MANY, mail.readCursor(CHAT))
    }

    @Test
    fun `a receipt still owed is for the letter that was read, not for a later one its writer gave the same id`() {
        runBlocking {
            register()
            writerSent("first")
        }
        letter(1L, "first")
        stoppedBeforeReceipts(through = 1L)
        journalRolledTwice()
        letter(101L, "first")
        runBlocking { writerSent("first") }

        val next = Daemon(ReadyHelpers())
        testApplication {
            next.mount(this)
            assertEquals("accepted", status(client, "first"), "the new letter is unread")
            next.delivery.startRecovery()
            receiptsReach(2)
            // The writer's helper keeps the receipt by the letter's id, which is all a receipt names.
            writerGotReceipt("first", at = System.currentTimeMillis())

            assertEquals(
                setOf("first" to DeliveryStatus.DELIVERED, "first" to DeliveryStatus.HELD),
                receipts.toSet(),
                "delivered for the old letter, held for the new one",
            )
            assertEquals("accepted", status(client, "first"), "the new letter is still unread")
            assertEquals(1L, mail.readCursor(CHAT))
            assertEquals(1L, mail.counts(CHAT).unread)

            assertEquals(HttpStatusCode.OK, ack(client, 101L))
            assertEquals("delivered", status(client, "first"))
            next.delivery.close()
        }
    }

    @Test
    fun `a new send is not delivered by an earlier letter's receipt while its own letter is still on its way`() =
        testApplication {
            val start = System.currentTimeMillis()
            register()
            writerSent("first", at = start)
            letter(1L, "first")
            val daemon = Daemon(ReadyHelpers())
            daemon.mount(this)
            assertEquals(HttpStatusCode.OK, ack(client, 1L))
            writerGotReceipt("first", at = System.currentTimeMillis())
            journalRolledTwice()
            assertEquals("delivered", status(client, "first"), "the earlier send, which the journal no longer holds")

            val resent = System.currentTimeMillis() + LATER_MS
            writerSent("first", at = resent)
            val beforeItsLetter = status(client, "first")
            writerGotReceipt("first", at = resent + LATER_MS)
            val afterALateReceipt = status(client, "first")
            letter(101L, "first")
            val withItsLetter = status(client, "first")
            assertEquals(HttpStatusCode.OK, ack(client, 101L))

            assertEquals(List(3) { "accepted" }, listOf(beforeItsLetter, afterALateReceipt, withItsLetter))
            assertEquals("delivered", status(client, "first"))
            daemon.delivery.close()
        }

    @Test
    fun `a new send is not delivered by the late receipt of an earlier command while its letter is on its way`() =
        testApplication {
            register()
            writerSent("first")
            letter(1L, "first")
            // The chat took the letter as a command, so the inbox never acknowledged it.
            mail.ackMessage(CHAT, "first")
            journalRolledTwice()
            val daemon = Daemon(ReadyHelpers())
            daemon.mount(this)

            val resent = System.currentTimeMillis() + LATER_MS
            writerSent("first", at = resent)
            writerGotReceipt("first", at = resent + LATER_MS)
            val beforeItsLetter = status(client, "first")
            letter(101L, "first")
            val withItsLetter = status(client, "first")

            assertEquals(List(2) { "accepted" }, listOf(beforeItsLetter, withItsLetter))
            daemon.delivery.close()
        }

    @Test
    fun `a send whose command started stays delivered when the journal no longer holds its letter`() = testApplication {
        val start = System.currentTimeMillis()
        register()
        writerSent("first", at = start)
        letter(1L, "first")
        val daemon = Daemon(ReadyHelpers())
        daemon.mount(this)
        assertEquals(HttpStatusCode.OK, ack(client, 1L))

        // A second letter under the id, whose command started: it was never acknowledged in the inbox.
        val resent = System.currentTimeMillis() + LATER_MS
        writerSent("first", at = resent)
        writerGotReceipt("first", at = resent + LATER_MS)
        journalRolledTwice(at = resent + 2 * LATER_MS)

        assertEquals("delivered", status(client, "first"))
        daemon.delivery.close()
    }

    @Test
    fun `a delivered send stays delivered when its chat's journal was purged`() = testApplication {
        val start = System.currentTimeMillis()
        register()
        writerSent("first", at = start)
        letter(1L, "first")
        val daemon = Daemon(ReadyHelpers())
        daemon.mount(this)
        assertEquals(HttpStatusCode.OK, ack(client, 1L))
        writerGotReceipt("first", at = start + LATER_MS)
        assertEquals("delivered", status(client, "first"))

        assertTrue(dir.resolve("state/peers/$CHAT").toFile().deleteRecursively())

        assertEquals("delivered", status(client, "first"), "with nothing left of the chat's journal")
        daemon.delivery.close()
    }

    @Test
    fun `a send to a Project chat on another machine is delivered by its receipt`() = testApplication {
        val start = System.currentTimeMillis()
        register()
        // That chat's journal is on its own machine, so nothing here can say more than the receipt.
        writerSent("first", at = start, to = "$CHAT@build-box")
        writerGotReceipt("first", at = start + LATER_MS)
        val daemon = Daemon(ReadyHelpers())
        daemon.mount(this)

        assertEquals("delivered", status(client, "first"))
        daemon.delivery.close()
    }

    @Test
    fun `a receipt still owed goes to the letter's writer, not to the writer of a later letter with its id`() {
        runBlocking { register() }
        letter(1L, "first", from = "alice", address = "uds:/run/x/alice.sock")
        stoppedBeforeReceipts(through = 1L)
        journalRolledTwice()
        letter(101L, "first", from = "bob", address = "uds:/run/x/bob.sock")

        Daemon(ReadyHelpers()).delivery.use {
            it.startRecovery()
            runBlocking { receiptsReach(2) }
        }

        assertEquals(listOf("uds:/run/x/alice.sock"), addresses.toList())
        assertEquals(1L, mail.counts(CHAT).unread)
    }

    @Test
    fun `a receipt that could not be delivered is sent by the next daemon`() {
        away.set(true)
        testApplication {
            register()
            letter(1L, "first")
            val daemon = Daemon(ReadyHelpers())
            daemon.mount(this)
            assertEquals(HttpStatusCode.OK, ack(client, 1L))
            daemon.delivery.close()
        }
        assertEquals(listOf("first"), missed.toList())
        assertFalse(mail.acknowledged(CHAT).single().told)

        away.set(false)
        Daemon(ReadyHelpers()).delivery.use {
            it.startRecovery()
            runBlocking { receiptsReach(1) }
        }

        assertEquals(listOf("first" to DeliveryStatus.DELIVERED), receipts.toList())
        assertEquals(0L, mail.counts(CHAT).unread)
    }

    @Test
    fun `a receipt is still owed to a writer whose helper was missing and that registers again`() {
        lateinit var first: Daemon
        testApplication {
            register()
            writerSent("first")
            letter(1L, "first")
            first = Daemon(WriterHelperMissing { first.store.revoke(WRITER) })
            first.mount(this)
            assertEquals(HttpStatusCode.OK, ack(client, 1L))
            first.delivery.close()
        }
        assertEquals(0, receipts.size)
        assertFalse(mail.acknowledged(CHAT).single().told)

        val next = Daemon(ReadyHelpers())
        next.delivery.use {
            runBlocking {
                next.store.register(PeerRequest(WRITER, dir.toString(), listOf("*")), emptySet())
                it.startRecovery()
                receiptsReach(1)
            }
        }

        assertEquals(listOf("first" to DeliveryStatus.DELIVERED), receipts.toList())
        assertEquals(listOf("uds:/run/x/$WRITER.sock"), addresses.toList())
    }

    @Test
    fun `nothing is owed to a writer with no inbox`() {
        away.set(true)
        testApplication {
            register()
            letter(1L, "first", address = "session:none")
            val daemon = Daemon(ReadyHelpers())
            daemon.mount(this)
            assertEquals(HttpStatusCode.OK, ack(client, 1L))
            daemon.delivery.close()
        }

        assertEquals(emptyList<String>(), missed.toList())
        assertTrue(mail.acknowledged(CHAT).single().told)
    }
}
