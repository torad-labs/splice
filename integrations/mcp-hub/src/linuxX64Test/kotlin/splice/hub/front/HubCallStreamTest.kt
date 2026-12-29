@file:OptIn(ExperimentalForeignApi::class)

package splice.hub.front

import kotlinx.cinterop.ExperimentalForeignApi
import kotlinx.cinterop.IntVar
import kotlinx.cinterop.UIntVar
import kotlinx.cinterop.addressOf
import kotlinx.cinterop.alloc
import kotlinx.cinterop.allocArray
import kotlinx.cinterop.convert
import kotlinx.cinterop.cstr
import kotlinx.cinterop.get
import kotlinx.cinterop.memScoped
import kotlinx.cinterop.ptr
import kotlinx.cinterop.reinterpret
import kotlinx.cinterop.sizeOf
import kotlinx.cinterop.toKString
import kotlinx.cinterop.usePinned
import kotlinx.cinterop.value
import kotlinx.serialization.json.JsonObject
import platform.posix.AF_UNIX
import platform.posix.O_CREAT
import platform.posix.O_TRUNC
import platform.posix.O_WRONLY
import platform.posix.SOCK_STREAM
import platform.posix.close
import platform.posix.getsockname
import platform.posix.listen
import platform.posix.mkdtemp
import platform.posix.ntohs
import platform.posix.open
import platform.posix.pipe
import platform.posix.rmdir
import platform.posix.sockaddr_in
import platform.posix.socket
import platform.posix.unlink
import platform.posix.write
import splice.hub.handshake.Holder
import splice.hub.holder.HolderControlWire
import splice.hub.http.ACCEPTED
import splice.hub.http.DaemonResponseParser
import splice.hub.http.HolderLink
import splice.hub.http.HttpConn
import splice.hub.http.HttpListener
import splice.hub.http.JsonText
import splice.hub.http.NOT_FOUND
import splice.hub.http.OK
import splice.hub.http.Request
import splice.hub.http.Rpc
import splice.hub.io.Bytes
import splice.hub.io.Clock
import splice.hub.io.IN
import splice.hub.io.Loop
import splice.hub.io.Sys
import splice.hub.io.UnixSocket
import splice.hub.lifecycle.Daemon
import splice.hub.lifecycle.HubFiles
import splice.hub.lifecycle.Links
import splice.hub.lifecycle.Timers
import splice.hub.lifecycle.Upgrade
import splice.hub.replace.NO_CONTENT
import splice.hub.replace.Route
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

/** What a session reads from the front while its request is out: over a real connection, with a pipe for the holder. */
class HubCallStreamTest {
    private val rig = HubCallRig()

    @AfterTest
    fun close() = rig.close()

    @Test
    fun aToolCallIsAnsweredAsAStreamFromTheStartAndItsConnectionServesTheNextRequest() {
        val client = rig.client(SESSION_A)
        client.send(toolCall(token = 5))
        val opened = client.text()
        assertTrue(opened.startsWith("HTTP/1.1 200 OK\r\nContent-Type: text/event-stream\r\n"), opened)

        val again = assertNotNull(client.conn.deadline()) - Clock().now()
        assertTrue(again < CLIENT_PATIENCE_MS, "the next sign of life is $again ms away")
        client.conn.due()
        assertTrue(client.text().contains(": keepalive\n\n"), client.text())

        val key = rig.forwardedKey()
        rig.fromHolder(progress("\"$key\""))
        rig.fromHolder("""{"jsonrpc":"2.0","id":"$key","result":{"content":[]}}""")
        assertEquals(
            listOf(progress("5"), """{"jsonrpc":"2.0","id":7,"result":{"content":[]}}"""),
            events(client.answer(OK)),
        )

        client.send("""{"jsonrpc":"2.0","id":8,"method":"ping"}""")
        assertEquals("""{"jsonrpc":"2.0","id":8,"result":{}}""", client.answer(OK))
    }

    @Test
    fun progressReachesOnlyTheCallItReportsOnWhenTwoSessionsUseOneToken() {
        val a = rig.client(SESSION_A)
        val b = rig.client(SESSION_B)
        a.send(toolCall(token = 1))
        val keyA = rig.forwardedKey()
        b.send(toolCall(token = 1))
        val keyB = rig.forwardedKey()

        rig.fromHolder(progress("\"$keyA\""))
        rig.fromHolder(progress("1"))
        listOf(keyA, keyB).forEach { rig.fromHolder("""{"jsonrpc":"2.0","id":"$it","result":{}}""") }

        val result = """{"jsonrpc":"2.0","id":7,"result":{}}"""
        assertEquals(listOf(progress("1"), result), events(a.answer(OK)))
        assertEquals(listOf(result), events(b.answer(OK)))
    }

    @Test
    fun aCancelledCallEndsItsStreamWithNoAnswerAndLetsAnUpgradeGoAhead() {
        val client = rig.client(SESSION_A)
        client.send(toolCall(token = 1))
        assertFalse(rig.upgradeReady(), "an upgrade may not cut off an answer that has begun")

        val other = rig.client(SESSION_A)
        other.send("""{"jsonrpc":"2.0","method":"notifications/cancelled","params":{"requestId":7}}""")

        assertEquals("", other.answer(ACCEPTED))
        assertEquals(emptyList(), events(client.answer(OK)))
        assertTrue(rig.upgradeReady())
    }

    @Test
    fun aCancelledCallStaysChargedUntilARecordingHolderSaysItsServerHasTheCancel() {
        checkNotNull(rig.holder.link).recorded = true
        val client = rig.client(SESSION_A)
        client.send(toolCall(token = 1))
        val key = rig.forwardedKey()

        val other = rig.client(SESSION_A)
        other.send("""{"jsonrpc":"2.0","method":"notifications/cancelled","params":{"requestId":7}}""")
        assertEquals("", other.answer(ACCEPTED))
        assertEquals(emptyList(), events(client.answer(OK)), "the client is let go at once")
        assertEquals(1, rig.hub.inFlight(), "the cancel may still be on its way to the server")

        rig.hub.relay.inbound.control(rig.holder, HolderControlWire.settled(key))
        assertEquals(0, rig.hub.inFlight())
    }

    @Test
    fun aLostHolderEndsTheStreamWithTheReason() {
        val client = rig.client(SESSION_A)
        client.send(toolCall(token = 1))
        rig.hub.relay.lost(rig.holder)

        val event = events(client.answer(OK)).single()
        assertTrue(event.contains("\"id\":7") && event.contains("the holder connection was lost"), event)
    }

    @Test
    fun aStoppingFrontEndsEveryBegunAnswerWithTheReason() {
        val atTheHolder = rig.client(SESSION_A)
        atTheHolder.send(toolCall(token = 1))
        rig.holder.ready = false
        val waitingForTheHolder = rig.client(SESSION_B)
        waitingForTheHolder.send(toolCall(token = 1))

        rig.stop()

        listOf(atTheHolder, waitingForTheHolder).forEach { client ->
            val event = events(client.answer(OK)).single()
            assertTrue(event.contains("\"id\":7") && event.contains("the MCP hub front stopped"), event)
        }
        assertEquals(1, rig.hub.inFlight(), "the call at the holder stays charged for the next front")
    }

    @Test
    fun aClientThatTakesNoStreamGetsOneJsonAnswer() {
        val noStream = listOf(
            "application/json",
            "application/json, text/event-stream;q=0",
            "application/json, text/event-stream-extra",
        )
        for (accept in noStream) {
            val client = rig.client(SESSION_A)
            client.send(toolCall(token = 1), accept = accept)
            assertEquals("", client.text(), accept)

            rig.fromHolder("""{"jsonrpc":"2.0","id":"${rig.forwardedKey()}","result":{}}""")
            assertTrue(client.text().contains("Content-Type: application/json\r\n"), client.text())
            assertEquals("""{"jsonrpc":"2.0","id":7,"result":{}}""", client.answer(OK))
        }
    }

    @Test
    fun aSessionIsNotFoundAtAnotherServersAddress() {
        val stream = rig.client(SESSION_A)
        stream.request("GET", "/mcp/$SERVER")
        assertTrue(stream.text().contains(": stream open\n\n"), stream.text())

        val stray = rig.client(SESSION_A)
        stray.request("GET", "/mcp/other")
        stray.answer(NOT_FOUND)
        stray.request("DELETE", "/mcp/other")
        assertEquals("", stray.answer(OK), "ending a session this address does not have is no error")

        assertFalse(stream.conn.closed, "the session keeps its stream")
        stray.send("""{"jsonrpc":"2.0","id":8,"method":"ping"}""")
        assertEquals("""{"jsonrpc":"2.0","id":8,"result":{}}""", stray.answer(OK))
    }

    @Test
    fun requestsThatArriveTogetherAreAnsweredInOrder() {
        val client = rig.client(SESSION_A)
        client.write((1..PIPELINED).joinToString("") { client.post("""{"jsonrpc":"2.0","id":$it,"method":"ping"}""") })

        val answered = Regex("\"id\":(\\d+)").findAll(client.text()).map { it.groupValues[1].toInt() }.toList()
        assertEquals((1..PIPELINED).toList(), answered)
    }

    @Test
    fun aHeadOverTheLimitClosesTheConnectionEvenWhenItsEndHasArrived() {
        val client = rig.client(SESSION_A)
        val start = "GET /mcp/$SERVER HTTP/1.1\r\nAuthorization: Bearer $ACCESS_KEY\r\nX-Pad: "
        client.write(start + "a".repeat(HEAD_LIMIT - start.length))
        assertFalse(client.conn.closed)

        client.write("a\r\n\r\n")
        assertTrue(client.conn.closed)
    }

    @Test
    fun aKeptListingAnswersOnlyTheFirstPageOfAServerThatIsNotUp() {
        rig.keepListing("""{"initialize":{},"tools":{"tools":[],"nextCursor":"p2"}}""")
        rig.holder.ready = false
        val first = rig.client(SESSION_A)
        first.send("""{"jsonrpc":"2.0","id":7,"method":"tools/list"}""")
        assertEquals("""{"jsonrpc":"2.0","id":7,"result":{"tools":[],"nextCursor":"p2"}}""", first.answer(OK))

        first.send(listPage("p2"))
        assertEquals("", first.text(), "page two is the server's to answer")
    }

    @Test
    fun aServerWhoseHolderIsGoneListsWhatTheDaemonSaysItRunsNow() {
        rig.keepListing("""{"initialize":{},"tools":{"tools":[{"name":"old"}]}}""")
        val listing = rig.listingFile("listing-now.json", """{"initialize":{},"tools":{"tools":[{"name":"new"}]}}""")
        rig.daemonAnswers = {
            OK to """{"socket":"$HOLDER_SOCKET","generation":"g2","shared":true,"listing":"$listing"}"""
        }
        rig.holder.ready = false
        rig.hub.routes.forget(HOLDER_SOCKET)

        val client = rig.client(SESSION_A)
        client.send(LIST)
        rig.runUntil("the list to be answered") { client.text().isNotEmpty() }
        assertEquals("""{"jsonrpc":"2.0","id":7,"result":{"tools":[{"name":"new"}]}}""", client.answer(OK))
        assertEquals(listOf("/api/mcp/hub/resolve"), rig.asked.map { it.path }, "listing tools starts no server")
    }

    @Test
    fun theFirstPageOfAToolListIsHandedToTheDaemonAndALaterOneIsNot() {
        val client = rig.client(SESSION_A)
        client.send(listPage("p2"))
        rig.fromHolder("""{"jsonrpc":"2.0","id":"${rig.forwardedKey()}","result":{"tools":[]}}""")
        client.answer(OK)
        assertFalse(rig.holder.listed, "a later page is not where a new session's list starts")

        client.send(LIST)
        rig.fromHolder("""{"jsonrpc":"2.0","id":"${rig.forwardedKey()}","result":{"tools":[],"nextCursor":"p2"}}""")
        assertTrue(rig.holder.listed, "a server that now pages its list replaces the one kept before")

        rig.runUntil("the daemon to be handed the list") { rig.asked.isNotEmpty() }
        val handed = rig.asked.single()
        assertEquals("/api/mcp/hub/listing", handed.path)
        assertEquals(
            """{"server":"$SERVER","launch":"","initialize":{},"tools":{"tools":[],"nextCursor":"p2"}}""",
            handed.body,
        )
    }

    private fun toolCall(token: Int): String =
        """{"jsonrpc":"2.0","id":7,"method":"tools/call",""" +
            """"params":{"name":"slow","_meta":{"progressToken":$token}}}"""

    private fun progress(token: String): String =
        """{"jsonrpc":"2.0","method":"notifications/progress","params":{"progressToken":$token,"progress":1}}"""

    private fun listPage(cursor: String): String =
        """{"jsonrpc":"2.0","id":7,"method":"tools/list","params":{"cursor":"$cursor"}}"""

    private fun events(stream: String): List<String> =
        stream.lines().filter { it.startsWith("data: ") }.map { it.removePrefix("data: ") }
}

/** One session's connection to the front, seen from the client. */
internal class HubClient(private val session: String, private val sys: Sys, private val fd: Int, val conn: HttpConn) {
    private val received = Bytes()

    fun send(message: String, accept: String = "application/json, text/event-stream") = write(post(message, accept))

    fun post(message: String, accept: String = "application/json, text/event-stream"): String =
        head("POST", "/mcp/$SERVER") +
            "Accept: $accept\r\nContent-Length: ${message.encodeToByteArray().size}\r\n\r\n$message"

    /** Sends a request with no body. */
    fun request(method: String, path: String) = write(head(method, path) + "\r\n")

    fun write(text: String) {
        assertTrue(sys.flush(fd, Bytes().also { it.append(text) }))
        conn.ready(IN)
    }

    private fun head(method: String, path: String): String =
        "$method $path HTTP/1.1\r\nAuthorization: Bearer $ACCESS_KEY\r\nMcp-Session-Id: $session\r\n"

    /** What has arrived and is not yet read by [answer]. */
    fun text(): String {
        do {
            val read = sys.readInto(fd, received)
        } while (read > 0)
        return received.text(0, received.size)
    }

    /** The body of the one complete answer that has arrived; an unfinished stream is no answer. */
    fun answer(status: Int): String {
        val raw = text()
        val parsed = assertNotNull(DaemonResponseParser().parse(received), "not one complete answer: $raw")
        received.clear()
        assertEquals(status, parsed.status)
        return parsed.body
    }

    fun close() = sys.release(fd)
}

/** A front with one ready holder, and a stand-in for the daemon behind it. */
internal class HubCallRig {
    private val dir = memScoped {
        checkNotNull(mkdtemp("/tmp/splice-hub-calls-XXXXXX".cstr.getPointer(this))).toKString()
    }
    private val clock = Clock()
    private val sys = Sys()
    private val loop = Loop(clock)
    val files = HubFiles(dir)

    /** What the front asked the daemon, oldest first. */
    val asked = ArrayList<Request>()

    /** The status and body the daemon answers a request with. */
    var daemonAnswers: (Request) -> Pair<Int, String> = { NO_CONTENT to "" }
    private val daemon = HttpListener(sys.listenTcp(0), sys, loop, clock, { _, _ -> true }) { conn, request ->
        asked += request
        val (status, body) = daemonAnswers(request)
        conn.closing = true
        conn.reply(status, body)
    }.also(loop::add)
    private val listener = socket(AF_UNIX, SOCK_STREAM, 0)
    private val clients = ArrayList<HubClient>()
    private val ends = memScoped {
        val pair = allocArray<IntVar>(2)
        check(pipe(pair) == 0)
        sys.nonblocking(pair[0]) to sys.nonblocking(pair[1])
    }
    val hub = Hub(
        files,
        Daemon(sys, loop, clock, portOf(daemon.fd), files),
        Links(sys, loop),
        Timers(clock).also(loop::add),
        clock,
    )
    val route: Route = hub.routes.of(SERVER, "").apply {
        socket = HOLDER_SOCKET
        generation = GENERATION
    }
    val holder: Holder = hub.holders.remember(HOLDER_SOCKET).apply {
        generation = GENERATION
        attestedGeneration = GENERATION
        ready = true
        init = JsonObject(emptyMap())
        link = HolderLink(ends.second, HOLDER_SOCKET, sys, {}, {})
    }

    init {
        writeFile("$dir/access-key", ACCESS_KEY)
        check(UnixSocket().bind(listener, "$dir/front.sock") && listen(listener, 2) == 0)
    }

    fun client(session: String): HubClient {
        hub.sessions.getOrPut(session) { Session(session, route) }
        val fd = sys.connectUnix("$dir/front.sock")
        check(fd >= 0)
        val conn = HttpConn(sys.accept(listener), sys, clock, files::admits, hub.http::handle)
        loop.add(conn)
        return HubClient(session, sys, fd, conn).also(clients::add)
    }

    /** The wire id of the one request the holder has been sent since the last read. */
    fun forwardedKey(): String {
        val sent = Bytes()
        sys.readInto(ends.first, sent)
        val request = JsonText.objectOrNull(sent.text(0, sent.size))
        return assertNotNull(Rpc.str(request, Rpc.ID), "the holder was sent no request")
    }

    fun fromHolder(line: String) = hub.relay.inbound.fromHolder(holder, checkNotNull(JsonText.objectOrNull(line)))

    fun keepListing(text: String) {
        route.listing = listingFile("listing.json", text)
    }

    fun listingFile(name: String, text: String): String = "$dir/$name".also { writeFile(it, text) }

    /** Runs the front and the daemon until [met]. */
    fun runUntil(what: String, met: () -> Boolean) {
        val until = clock.now() + RUN_BUDGET_MS
        loop.run { met() || clock.now() > until }
        assertTrue(met(), "waited too long for $what")
    }

    fun runFor(millis: Long) {
        val until = clock.now() + millis
        loop.run { clock.now() >= until }
    }

    private fun portOf(fd: Int): Int = memScoped {
        val address = alloc<sockaddr_in>()
        val size = alloc<UIntVar>()
        size.value = sizeOf<sockaddr_in>().convert()
        check(getsockname(fd, address.ptr.reinterpret(), size.ptr) == 0)
        ntohs(address.sin_port).toInt()
    }

    fun stop() = hub.stop(loop)

    fun upgradeReady(): Boolean = Upgrade(sys, files, emptyList()).settled(loop, hub.inFlight())

    fun close() {
        loop.all().forEach { it.close() }
        clients.forEach(HubClient::close)
        close(listener)
        close(ends.first)
        close(ends.second)
        listOf("access-key", "front.json", "front.sock", "listing.json", "listing-now.json")
            .forEach { unlink("$dir/$it") }
        rmdir(dir)
    }

    private fun writeFile(path: String, text: String) {
        val fd = open(path, O_WRONLY or O_CREAT or O_TRUNC, OWNER_READ_WRITE)
        check(fd >= 0)
        val bytes = text.encodeToByteArray()
        bytes.usePinned { write(fd, it.addressOf(0), bytes.size.convert()) }
        close(fd)
    }
}

private const val SERVER = "slow"
private const val SESSION_A = "session-a"
private const val SESSION_B = "session-b"
private const val HOLDER_SOCKET = "/tmp/splice-hub-calls-no-holder.sock"
private const val GENERATION = "g1"
private const val ACCESS_KEY = "abababababababababababababababababababababababababababababababab"
private const val LIST = """{"jsonrpc":"2.0","id":7,"method":"tools/list"}"""
private const val OWNER_READ_WRITE = 0x180 // 0600
private const val RUN_BUDGET_MS = 5_000L

/** Small requests that fit in one read of a connection. */
private const val PIPELINED = 100

/** The bytes a request's head may have before its blank line. */
private const val HEAD_LIMIT = 64 * 1024

/** How long Claude Code waits to hear from a server it has called. */
private const val CLIENT_PATIENCE_MS = 60_000L
