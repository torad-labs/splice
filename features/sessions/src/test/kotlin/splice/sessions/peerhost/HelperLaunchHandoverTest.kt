package splice.sessions.peerhost

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNotEquals
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import splice.core.util.EnvReader
import splice.core.util.INVOCATION_ID
import splice.core.util.WallClock
import splice.sessions.peer.helper.HelperFiles
import splice.storage.io.SecureFile
import java.io.InputStream
import java.io.OutputStream
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.StandardCopyOption
import java.nio.file.attribute.FileTime
import java.util.concurrent.atomic.AtomicLong

class HelperLaunchHandoverTest {
    @Test
    fun `PeerBuild keeps its boot snapshot when splice jar is replaced on disk until a new daemon boots`(
        @TempDir dir: Path,
    ) {
        val jar = dir.resolve("splice.jar")
        Files.writeString(jar, "jar-v1")
        Files.setLastModifiedTime(jar, FileTime.fromMillis(1_000L))

        val runningDaemonBuild = PeerBuild(jar.toString())
        val atBoot = runningDaemonBuild.current()

        // Atomic replacement of splice.jar on disk (different size and mtime), as install.sh performs.
        val replacement = dir.resolve("splice.jar.tmp")
        Files.writeString(replacement, "jar-v2-with-different-size")
        Files.setLastModifiedTime(replacement, FileTime.fromMillis(9_000L))
        Files.move(replacement, jar, StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE)

        assertEquals(atBoot, runningDaemonBuild.current(), "running daemon must keep serving its own boot build")
        val restartedDaemonBuild = PeerBuild(jar.toString())
        assertNotEquals(atBoot, restartedDaemonBuild.current(), "restarted daemon must see the replaced jar")
    }

    @Test
    fun `older-build host started earlier does not suppress takeover, and stuck host escalates to SIGKILL`(
        @TempDir dir: Path,
    ) {
        val state = dir.resolve("state")
        val settings = dir.resolve("settings")
        val registry = Files.createDirectories(dir.resolve("registry"))
        val places = PeerPlaces(settings, state, listOf(registry), runtimeDir = null)
        val files = PeerHostFiles(state)
        check(SecureFile.ownerOnlyDirectory(files.dir) == null)

        val now = AtomicLong(1_000L)
        var activeBuild = "0.7.0+old"
        val build = object : PeerBuildSource {
            override fun current(): String = activeBuild
            override fun classPath(): String = dir.resolve("splice.jar").toString()
        }
        val signals = mutableListOf<Pair<Long, Boolean>>()
        val spawned = mutableListOf<List<String>>()
        val launcher = HelperLaunch(
            places = places,
            env = EnvReader { null },
            build = build,
            clock = WallClock { now.get() },
            signaller = HostSignaller { pid, force -> signals += pid to force },
            starter = HostProcessStarter { cmd ->
                spawned += cmd
                StubAliveProcess()
            },
        )

        // Start host on old build; launcher records `started` as alive for "0.7.0+old".
        assertNull(launcher.launch("alpha"))
        assertEquals(1, spawned.size)
        val self = HelperFiles().self(now.get())
        files.write(HostFile(self.pid, self.procStart, self.startedAt, "0.7.0+old"))

        // Upgrade build while the previously started old-build host is still alive.
        activeBuild = "0.7.0+new"
        assertNull(launcher.launch("alpha"))
        assertEquals(listOf(self.pid to false), signals, "first handover attempt must send SIGTERM")
        assertEquals(2, spawned.size, "old-build started process must not suppress spawning the new build")

        // Before grace period elapses: SIGTERM again, no duplicate new-build spawn while new host is starting.
        now.set(1_000L + HOST_TERM_GRACE_MS - 1L)
        assertNull(launcher.launch("alpha"))
        assertEquals(listOf(self.pid to false, self.pid to false), signals)
        assertEquals(2, spawned.size)

        // Past grace period with old host still refusing to leave: escalate to SIGKILL.
        now.set(1_000L + HOST_TERM_GRACE_MS)
        assertNull(launcher.launch("alpha"))
        assertEquals(listOf(self.pid to false, self.pid to false, self.pid to true), signals)
    }

    @Test
    fun `a directory named systemd-run cannot hide a usable setsid from a peer launch`(@TempDir dir: Path) {
        Files.createDirectory(dir.resolve("systemd-run"))
        val setsid = Files.createFile(dir.resolve("setsid"))
        check(setsid.toFile().setExecutable(true))
        val env = mapOf(INVOCATION_ID to "unit", "PATH" to dir.toString())
        var executable: String? = null
        val launcher = HelperLaunch(
            PeerPlaces(dir, dir, emptyList(), runtimeDir = null),
            EnvReader(env::get),
            starter = HostProcessStarter { command ->
                executable = command.first()
                StubAliveProcess()
            },
        )
        assertNull(launcher.launch("alpha"))
        assertEquals(setsid.toString(), executable)
    }

    private class StubAliveProcess : Process() {
        override fun getOutputStream(): OutputStream = OutputStream.nullOutputStream()
        override fun getInputStream(): InputStream = InputStream.nullInputStream()
        override fun getErrorStream(): InputStream = InputStream.nullInputStream()
        override fun waitFor(): Int = 0
        override fun exitValue(): Int = 0
        override fun destroy() = Unit
        override fun isAlive(): Boolean = true
    }
}
