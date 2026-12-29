// A sender that repeats a message over the inbox socket after the journal rolled: an id either file still holds is
// answered as a repeat, and one whose record went with the oldest file is a new message, as it is after a restart.
package splice.sessions.peer.journal

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertInstanceOf
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import splice.core.util.ElapsedClock
import splice.core.util.JsonScalars
import splice.core.util.LogSink
import splice.core.util.WallClock
import splice.sessions.note.PeerNoteSocket
import splice.sessions.note.PeerTargets
import splice.sessions.peer.helper.HelperLog
import splice.sessions.peer.helper.PeerInboxServer
import splice.sessions.peer.helper.PeerSockets
import splice.sessions.peer.helper.SocketBind
import splice.sessions.peer.store.PeerSender
import splice.sessions.registry.SessionListing
import splice.sessions.registry.SessionRecord
import splice.sessions.registry.SessionSource
import java.net.UnixDomainSocketAddress
import java.nio.ByteBuffer
import java.nio.channels.SocketChannel
import java.nio.file.Path

class PeerInboxRollTest {
    @TempDir
    lateinit var dir: Path

    private val log = LogSink { }
    private val user = System.getProperty("user.name")

    /** Ten seconds pass between frames, so the inbound limits never refuse one here. */
    private var now = 0L
    private val clock = ElapsedClock {
        now += STEP_MS
        now
    }

    private val nobody = object : SessionSource {
        override fun read(): List<SessionRecord> = emptyList()

        override fun list(): SessionListing = SessionListing(read())
    }

    /** The ids the journal holds once a sender wrote a message under each of [ids], in order, on one connection. The
     *  last id has to be a new one: its record says that every frame before it was handled. */
    private fun journaledAfter(ids: List<String>): List<String?> = runBlocking {
        val socket = dir.resolve("s").resolve("in.sock")
        val bound = assertInstanceOf(SocketBind.Bound::class.java, PeerSockets(dir, null, user).bind(socket))
        val journal = PeerJournal(dir.resolve("journal"), log, rotateBytes = THREE_MESSAGES)
        val inbox = PeerInbox(journal, PeerNoteSocket(Dispatchers.IO), PeerSender("$socket", "harbor"), log, clock)
        val helperLog = HelperLog(dir.resolve("helper.log"), WallClock(System::currentTimeMillis))
        val targets = PeerTargets(nobody)
        val server = PeerInboxServer(bound.channel, "token", inbox, targets, helperLog, Dispatchers.IO, user)
        val serving = launch { server.serve() }
        try {
            SocketChannel.open(UnixDomainSocketAddress.of(socket)).use { sender ->
                val frames = ByteBuffer.wrap(ids.joinToString("") { frame(it) }.toByteArray())
                launch(Dispatchers.IO) { while (frames.hasRemaining()) sender.write(frames) }.join()
            }
            withTimeout(DEADLINE_MS) {
                while (ids.last() !in held(journal)) delay(POLL_MS)
            }
            held(journal)
        } finally {
            serving.cancel()
            bound.channel.close()
        }
    }

    private fun frame(id: String): String =
        """{"type":"user","msg_id":"$id","message":{"role":"user","content":"${"x".repeat(TEXT_CHARS)}"}}""" + "\n"

    private fun held(journal: PeerJournal): List<String?> =
        journal.read(0, PEER_JOURNAL_READ_MAX, setOf("message")).items.map { JsonScalars.str(it, "id") }

    @Test
    fun `an id is taken for as long as one of the journal's two files holds its message, and no longer`() {
        // Three messages fill a file, so m-1 to m-3 are gone once m-7 comes, and m-1 sent again rolls m-4 to m-6 away.
        val sent = (1..9).map { "m-$it" } + listOf("m-9", "m-1", "m-7", "m-4", "end")
        assertEquals(listOf("m-7", "m-8", "m-9", "m-1", "m-4", "end"), journaledAfter(sent))
    }
}

// why: a file of the journal holds three records of ten thousand characters, with room for their other fields.
private const val TEXT_CHARS = 10_000
private const val THREE_MESSAGES = 35_000L

// why: ten seconds between frames refills the sender's inbound bucket before every one.
private const val STEP_MS = 10_000L

// why: a journal append follows the frame within milliseconds; this is how often the test looks for it.
private const val POLL_MS = 10L

// why: a deadline for a local socket round trip, not a duration the test waits.
private const val DEADLINE_MS = 30_000L
