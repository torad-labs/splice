@file:OptIn(ExperimentalForeignApi::class, ObsoleteWorkersApi::class)

package splice.hub.holder

import kotlinx.cinterop.ExperimentalForeignApi
import kotlinx.cinterop.cstr
import kotlinx.cinterop.memScoped
import kotlinx.cinterop.toKString
import platform.posix.mkdtemp
import platform.posix.rmdir
import platform.posix.usleep
import platform.posix.waitpid
import splice.hub.io.Bytes
import splice.hub.io.Clock
import splice.hub.io.Sys
import kotlin.native.concurrent.ObsoleteWorkersApi
import kotlin.native.concurrent.TransferMode
import kotlin.native.concurrent.Worker
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

class HolderSettlementTest {
    private val toServer = Bytes()
    private val toControl = Bytes()
    private val settlement = HolderSettlement(toServer, toControl).also { it.controlChanged(true) }

    @Test
    fun cancelledCallsTheServerNeverAnswersLeaveRoomForNewCalls() {
        for (n in 1..CANCELLED_CALLS) {
            val key = "f:$n"
            settlement.acceptClient(call(key), recorded = true)
            settlement.acceptClient(cancel(key), recorded = true)
            assertEquals(emptyList(), events(), "call $n is still the server's until it has the cancel")

            settlement.serverFed(toServer.size)
            assertEquals(listOf(HolderProtocol.Event.Settled(key)), events())
            settlement.acceptControl(HolderControlWire.acknowledge(key))
        }
    }

    @Test
    fun aCancelledCallAnsweredAnywaySettlesOnce() {
        settlement.acceptClient(call("f:1"), recorded = true)
        settlement.acceptClient(cancel("f:1"), recorded = true)
        settlement.serverFed(toServer.size)
        assertEquals(listOf(HolderProtocol.Event.Settled("f:1")), events())

        settlement.clientDelivered("""{"jsonrpc":"2.0","id":"f:1","result":{}}""")
        assertEquals(emptyList(), events())
    }

    @Test
    fun aServerThatClosedItsInputStillDeliversItsLastOutput() {
        val run = HolderRun("exec 0<&-; echo closed; sleep 1; echo last")
        run.send("\n")
        run.readUntil("closed\n")

        run.send("a line the server no longer reads\n")
        assertEquals("closed\nlast\n", run.readToEnd())
        assertEquals(0, run.exitCode())
    }

    @Test
    fun anAnswerTooLongForTheFrontFailsOnlyItsOwnCall() {
        // the id before, between and after the other two members: a server may write them in any order
        val answers = listOf(
            """{"jsonrpc":"2.0","id":"f:1","result":"""" to """"}""",
            """{"id":"f:2","jsonrpc":"2.0","result":"""" to """"}""",
            """{"result":"""" to """","jsonrpc":"2.0","id":"f:3"}""",
        )
        val filler = """head -c $HOLDER_BUFFER_CAP /dev/zero | tr '\0' a"""
        val script = answers.joinToString("; ") { (start, end) -> "printf '$start'; $filler; printf '$end\\n'" }
        val run = HolderRun("""$script; echo '{"jsonrpc":"2.0","id":"f:4","result":{}}'""")
        run.send("\n")

        val lines = run.readToEnd().trimEnd().lines()
        val calls = listOf("f:1", "f:2", "f:3", "f:4")
        assertEquals(calls, lines.map(HolderProtocol::response), "$lines")
        assertEquals(listOf(true, true, true, false), lines.map { "\"error\"" in it }, "$lines")
        assertEquals(0, run.exitCode())

        calls.forEach { settlement.acceptClient(call(it), recorded = true) }
        lines.forEach(settlement::clientDelivered)
        assertEquals(calls.map { HolderProtocol.Event.Settled(it) }, events(), "each call is released")
    }

    @Test
    fun aServerSomethingElseReapedHasNoExitCodeOfItsOwn() {
        val server = Server(listOf("true"))
        assertEquals(server.pid, waitpid(server.pid, null, 0))
        assertEquals(EXIT_NOT_KNOWN, server.exitCode())
    }

    private fun call(key: String): String = """{"jsonrpc":"2.0","id":"$key","method":"tools/call"}"""

    private fun cancel(key: String): String =
        """{"jsonrpc":"2.0","method":"notifications/cancelled","params":{"requestId":"$key"}}"""

    /** What the holder told the front since the last read. */
    private fun events(): List<HolderProtocol.Event> {
        val lines = toControl.text(0, toControl.size).lines()
        toControl.clear()
        return lines.filter(String::isNotBlank).map { assertNotNull(HolderProtocol.event(it), "not an event: $it") }
    }
}

/** A holder serving the shell [script] on a thread of its own, and one client connected to its socket. */
private class HolderRun(script: String) {
    private val dir = memScoped {
        checkNotNull(mkdtemp("/tmp/splice-holder-run-XXXXXX".cstr.getPointer(this))).toKString()
    }
    private val sys = Sys()
    private val clock = Clock()
    private val received = Bytes()
    private val worker = Worker.start()
    private val holder = worker.execute(TransferMode.SAFE, { "$dir/holder" to script }) { (socket, command) ->
        Holder(socket, listOf("sh", "-c", command)).run()
    }
    private val client = connected()

    fun send(text: String) = assertTrue(sys.flush(client, Bytes().also { it.append(text) }))

    fun readUntil(text: String) = waitFor("the output $text") {
        sys.readInto(client, received)
        received.text(0, received.size).contains(text)
    }

    /** Everything the client has received once the holder has closed its connection. */
    fun readToEnd(): String {
        waitFor("the holder to finish") { sys.readInto(client, received) == 0 }
        return received.text(0, received.size)
    }

    fun exitCode(): Int {
        val code = holder.result
        worker.requestTermination().result
        sys.release(client)
        rmdir(dir)
        return code
    }

    private fun connected(): Int {
        var fd = -1
        waitFor("the holder's socket") {
            fd = sys.connectUnix("$dir/holder")
            fd >= 0
        }
        return fd
    }

    private fun waitFor(what: String, met: () -> Boolean) {
        val until = clock.now() + RUN_BUDGET_MS
        while (!met()) {
            check(clock.now() < until) { "waited too long for $what" }
            usleep(POLL_MICROS)
        }
    }
}

/** One more than the calls a holder retains at once. */
private const val CANCELLED_CALLS = 513
private const val EXIT_NOT_KNOWN = 125
private const val RUN_BUDGET_MS = 30_000L
private const val POLL_MICROS = 1_000u
