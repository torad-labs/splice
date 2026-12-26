package splice.sessions.peerhost

import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.async
import kotlinx.coroutines.runBlocking
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import splice.core.util.LogSink
import splice.sessions.peer.helper.PeerStateFiles
import splice.sessions.peer.store.PeerRequest
import splice.sessions.peer.store.PeerStore
import java.nio.channels.FileChannel
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.StandardOpenOption

class PeerMailboxPurgeTest {
    @Test
    fun `purge waits for the host's final write after its anchor exits`(@TempDir dir: Path) = runBlocking {
        val mail = PeerMailbox(PeerStore(dir.resolve("settings")), dir, LogSink {})
        val files = PeerStateFiles(dir, "research")
        Files.createDirectories(files.dir)
        val purge = FileChannel.open(files.lock, StandardOpenOption.CREATE, StandardOpenOption.WRITE).use { channel ->
            channel.lock().use {
                val pending = async(start = CoroutineStart.UNDISPATCHED) { mail.purge("research") }
                assertTrue(Files.exists(files.lock), "the host still owns this mailbox")
                Files.writeString(files.helperLog, "stopped")
                pending
            }
        }
        purge.await()
        assertFalse(Files.exists(files.dir))
    }

    @Test
    fun `a replacement registration keeps its mailbox`(@TempDir dir: Path) {
        val store = PeerStore(dir.resolve("settings"))
        val mail = PeerMailbox(store, dir, LogSink {})
        val files = PeerStateFiles(dir, "research")
        Files.createDirectories(files.dir)
        Files.writeString(files.helperLog, "started")
        runBlocking { store.register(PeerRequest("research", dir.toString(), listOf("*")), emptySet()) }
        assertThrows(IllegalStateException::class.java) { runBlocking { mail.purge("research") } }
        assertTrue(Files.exists(files.helperLog))
    }
}
