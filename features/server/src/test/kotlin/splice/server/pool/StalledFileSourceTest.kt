// A state file on a file system that has stopped answering (docs/specs/server-mode.md, F4), as a network mount that
// hangs does: the poll says so in the time a URL or a command gets, keeps going, and reads the state once the file
// answers. Another process stands in for the mount by holding a lease on the file, which makes the kernel hold every
// open of it until the lease ends.
package splice.server.pool

import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.condition.EnabledOnOs
import org.junit.jupiter.api.condition.OS
import org.junit.jupiter.api.io.TempDir
import splice.core.server.UpstreamSignal
import splice.core.server.UpstreamState
import splice.core.topology.ServerState
import splice.upstream.Ticker
import java.nio.file.Files
import java.nio.file.Path

internal class StalledFileSourceTest {
    @TempDir
    private lateinit var dir: Path

    private var holder: Process? = null

    @AfterEach
    fun stop() {
        holder?.destroyForcibly()?.waitFor()
    }

    /** Holds every open of [file] until the process this starts is gone. */
    private fun stall(file: Path) {
        val lease = "use Fcntl; \$SIG{IO} = 'IGNORE'; open(my \$f, '+<', \$ARGV[0]) or die; " +
            "fcntl(\$f, 1024, 1) or die \"no lease: \$!\"; \$| = 1; print \"held\\n\"; sleep 120;"
        val process = ProcessBuilder("perl", "-e", lease, "$file").redirectErrorStream(true).start()
        holder = process
        assertEquals("held", process.inputStream.bufferedReader().readLine())
    }

    @Test
    @EnabledOnOs(OS.LINUX)
    fun `a state file that does not answer is reported in time, and read once it answers`() = runBlocking {
        val file = Files.writeString(dir.resolve("box.state"), "off")
        stall(file)
        val sampled = Channel<Unit>(Channel.UNLIMITED)
        val again = Channel<Boolean>(Channel.UNLIMITED)
        val poll = UpstreamStatePoll(
            ServerState(file = "box.state"),
            dir,
            ticker = Ticker {
                sampled.send(Unit)
                again.receive()
            },
        )
        poll.open()
        try {
            withTimeout(WITHIN_MS) { sampled.receive() }
            assertEquals("state file read timed out", poll.reading().lastError)

            checkNotNull(holder).destroyForcibly().waitFor()
            again.send(true)
            withTimeout(WITHIN_MS) { sampled.receive() }
            assertEquals(null, poll.reading().lastError)
            assertEquals(UpstreamSignal(UpstreamState.Off()), poll.reading().signal)
        } finally {
            // A read still held by the lease ends with it, so the poll can close.
            checkNotNull(holder).destroyForcibly().waitFor()
            poll.close()
        }
    }
}

// Past the five seconds a source gets, and short of the 45 the kernel lets a lease hold an open.
private const val WITHIN_MS = 20_000L
