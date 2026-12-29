// NEW: Dec 29, 2026: the start requests under <state dir>/peer-host/start, against a real peer-host process: a host
// that makes way never takes the request its successor was given, and a write cut short never keeps a host alive.
package splice.app.peerhost

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import splice.sessions.testing.PeerHostFixture
import java.nio.file.Files
import java.nio.file.Path
import java.util.concurrent.CompletableFuture
import java.util.concurrent.TimeUnit

// why: a host with nothing to serve leaves after 10 s; the rest is the start of its JVM on a loaded machine.
private const val HOST_EXIT_SECONDS = 30L
private const val OLDER_BUILD = "older"

class PeerHostRequestsTest {
    /** One host of [build], as the daemon starts it. */
    private class Host(dir: Path, build: String) : AutoCloseable {
        private val output = dir.resolve("host.out")
        private val process: Process

        init {
            val java = ProcessHandle.current().info().command().orElse("java")
            val classpath = System.getProperty("codeMode.testClasspath", System.getProperty("java.class.path"))
            val registry = Files.createDirectories(dir.resolve("registry"))
            val state = dir.resolve("state")
            val asStarted = PeerHostFixture.command(dir.resolve("settings"), state, registry, dir.resolve("run"))
            process = ProcessBuilder(listOf(java, "-cp", classpath) + asStarted.dropLast(1) + build)
                .redirectErrorStream(true).redirectOutput(output.toFile()).start()
        }

        fun left(): Boolean = process.waitFor(HOST_EXIT_SECONDS, TimeUnit.SECONDS)

        fun report(): String = Files.readString(output)

        override fun close() {
            process.destroyForcibly().waitFor()
        }
    }

    private fun state(dir: Path): Path = dir.resolve("state")

    private fun requests(dir: Path): Path = Files.createDirectories(state(dir).resolve("peer-host/start"))

    @Test
    fun `a request the next build was given while the older host read the last one stays`(@TempDir dir: Path) {
        val asked = requests(dir).resolve("research")
        // A pipe holds the older host in the middle of its read until this test has replaced the request.
        assertEquals(0, ProcessBuilder("mkfifo", asked.toString()).start().waitFor())
        Host(dir, OLDER_BUILD).use { host ->
            val opened = CompletableFuture.supplyAsync { Files.newOutputStream(asked) }
            opened.get(HOST_EXIT_SECONDS, TimeUnit.SECONDS).use { reading ->
                PeerHostFixture.request(state(dir), "research")
                reading.write(OLDER_BUILD.toByteArray())
            }
            assertTrue(host.left(), host.report())
        }

        assertTrue(Files.exists(asked), "the older host deleted its successor's request")
        assertEquals(PeerHostFixture.currentBuild, Files.readString(asked))
    }

    @Test
    fun `a request file whose write was cut short does not keep the host`(@TempDir dir: Path) {
        Files.writeString(requests(dir).resolve(".secure123.tmp"), PeerHostFixture.currentBuild)

        Host(dir, PeerHostFixture.currentBuild).use { host ->
            assertTrue(host.left(), "the host waits for a request that nobody made: ${host.report()}")
        }
    }
}
