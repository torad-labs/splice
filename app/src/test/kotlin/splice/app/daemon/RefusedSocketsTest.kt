// A start that refuses the sockets systemd handed it must leave the running daemon serving. It asked that daemon to
// retire first and read its own sockets afterwards, so moving `[server] listen` and restarting took every head down:
// the old daemon had stopped accepting, and each new one refused the same socket. Driven in a real JVM started as the
// launcher starts one, because LISTEN_PID has to name the process that becomes java.
package splice.app.daemon

import com.sun.net.httpserver.HttpServer
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import splice.app.DAEMON_REFUSED_EXIT
import splice.storage.config.StatePaths
import java.net.InetSocketAddress
import java.nio.file.Files
import java.nio.file.Path
import java.util.concurrent.CopyOnWriteArrayList

class RefusedSocketsTest {
    @Test
    fun `a start that refuses its sockets never asks the running daemon to retire`(@TempDir tmp: Path) {
        val paths = StatePaths(baseOverride = tmp.resolve("state"))
        Files.createDirectories(paths.stateDir)
        Files.writeString(paths.mgmtKeyFile, "test-mgmt-key")
        val asked = CopyOnWriteArrayList<String>()
        val running = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
        running.createContext("/") { ex ->
            asked += ex.requestURI.path
            ex.sendResponseHeaders(202, -1)
            ex.close()
        }
        running.start()
        DaemonLock(paths.daemonLockFile).use { held ->
            assertTrue(held.tryAcquire(), "the running daemon holds the lock")
            try {
                val (status, said) = successor(tmp, paths, running.address.port)

                assertEquals(DAEMON_REFUSED_EXIT, status, said)
                assertTrue("socket activation refused; nothing was bound" in said, said)
                assertTrue("LISTEN_FDNAMES is missing" in said, said)
                assertEquals(emptyList<String>(), asked, "the running daemon was asked to hand over\n$said")
            } finally {
                running.stop(0)
            }
        }
    }

    /** The daemon the launcher starts beside a running one, handed one socket that no name says the use of. */
    private fun successor(tmp: Path, paths: StatePaths, controlPort: Int): Pair<Int, String> {
        val config = Files.writeString(tmp.resolve("splice.toml"), "[daemon]\ncontrol_port = $controlPort\n")
        val child = ProcessBuilder(
            "sh",
            "-c",
            "LISTEN_PID=$$; export LISTEN_PID; exec \"$@\"",
            "sh",
            Path.of(System.getProperty("java.home"), "bin", "java").toString(),
            "-cp",
            System.getProperty("java.class.path"),
            "splice.app.MainKt",
            "daemon",
        ).redirectErrorStream(true)
        child.environment().apply {
            put("HOME", tmp.toString())
            put("SPLICE_CONFIG", config.toString())
            put("SPLICE_STATE_DIR", paths.stateDir.toString())
            put("SPLICE_SUCCEEDS", "1")
            put("LISTEN_FDS", "1")
            remove("LISTEN_FDNAMES")
        }
        val process = child.start()
        val said = process.inputStream.bufferedReader().use { it.readText() }
        return process.waitFor() to said
    }
}
