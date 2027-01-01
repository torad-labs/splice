// Inbox acknowledgments that arrive together, from two mailboxes of one daemon and from two daemons while one hands
// over to the next: the read cursor only ever goes up, so mail once read never comes back as unread.
package splice.sessions.peerhost

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import splice.core.util.LogSink
import splice.sessions.peer.helper.PeerStateFiles
import splice.sessions.peer.store.PeerStore
import java.nio.file.Files
import java.nio.file.Path
import java.util.concurrent.CompletableFuture
import java.util.concurrent.TimeUnit
import kotlin.concurrent.thread

private const val PEER = "harbor"

// why: each acknowledgment overlaps the other's with a fair chance; this many leave an unguarded cursor none to pass.
private const val ACKS = 400L

class PeerAckRaceTest {
    @TempDir
    lateinit var dir: Path

    @Test
    fun `two mailboxes of one daemon never move the read cursor back`() = race(processes = 1, mailboxes = 2)

    @Test
    fun `two daemons never move the read cursor back`() = race(processes = 2, mailboxes = 1)

    /** Every racer acknowledges its own share of the seqs, in order, all of them from the same moment. */
    private fun race(processes: Int, mailboxes: Int) {
        val racers = processes * mailboxes
        val last = ACKS * racers
        val state = Files.createDirectories(PeerStateFiles(dir, PEER).dir)
        val newest = """{"v":1,"seq":$last,"at":1,"kind":"message","id":"m"}"""
        Files.writeString(state.resolve("journal.jsonl"), newest + "\n")
        val daemons = mutableListOf<Process>()
        try {
            repeat(processes) { n ->
                val first = n * mailboxes + 1
                daemons += ProcessBuilder(
                    ProcessHandle.current().info().command().orElse("java"),
                    "-cp",
                    System.getProperty("java.class.path"),
                    AckingDaemon::class.java.name,
                    dir.toString(),
                    "$first",
                    "$mailboxes",
                    "$racers",
                ).redirectErrorStream(true).start()
            }
            // A read on the test thread could block forever before waitFor, even after a child
            // acknowledged readiness. Drain both pipes concurrently, under the same exit budget.
            val answers = daemons.map { it.inputStream.bufferedReader() }
            val ready = answers.map { CompletableFuture.supplyAsync { it.readLine() } }
            ready.forEach { assertEquals("ready", it.get(EXIT_S, TimeUnit.SECONDS)) }
            daemons.forEach { it.outputStream.close() }
            val output = answers.map { CompletableFuture.supplyAsync { it.use { reader -> reader.readText().trim() } } }
            daemons.forEach { assertTrue(it.waitFor(EXIT_S, TimeUnit.SECONDS), "a daemon did not exit") }
            assertEquals(List(processes) { "" }, output.map { it.get(EXIT_S, TimeUnit.SECONDS) })
            daemons.forEach { assertEquals(0, it.exitValue()) }
        } finally {
            daemons.forEach { if (it.isAlive) it.destroyForcibly() }
            daemons.forEach { assertTrue(it.waitFor(EXIT_S, TimeUnit.SECONDS), "a daemon survived cleanup") }
        }
        assertEquals("$last", Files.readString(state.resolve("read.cursor")))
    }
}

/** One daemon's mailboxes, each acknowledging every [racers]th seq from its own first one. It prints each time a
 *  mailbox sees the cursor lower than it saw it before, and nothing else. */
object AckingDaemon {
    @JvmStatic
    fun main(args: Array<String>) {
        val state = Path.of(args[0])
        val first = args[1].toInt()
        val racers = args[3].toInt()
        val mailboxes = List(args[2].toInt()) { PeerMailbox(PeerStore(state.resolve("settings")), state, LogSink { }) }
        println("ready")
        System.out.flush()
        System.`in`.read()
        mailboxes.mapIndexed { n, mail -> thread { acknowledge(mail, first + n, racers) } }.forEach { it.join() }
    }

    private fun acknowledge(mail: PeerMailbox, first: Int, racers: Int) {
        var seen = 0L
        for (n in 0 until ACKS) {
            seen = look(mail, seen)
            seen = maxOf(seen, mail.ack(PEER, first + n * racers).through)
            seen = look(mail, seen)
        }
    }

    private fun look(mail: PeerMailbox, seen: Long): Long {
        val cursor = mail.readCursor(PEER)
        if (cursor < seen) println("the read cursor went back from $seen to $cursor")
        return maxOf(seen, cursor)
    }
}

// why: a deadline for a process whose work is already done, not a duration.
private const val EXIT_S = 30L
