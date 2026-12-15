package splice.lifecycle.gym

import org.junit.jupiter.api.Assertions.assertArrayEquals
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertInstanceOf
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.condition.EnabledOnOs
import org.junit.jupiter.api.condition.OS
import org.junit.jupiter.api.io.TempDir
import splice.lifecycle.seatd.SeatdPlatform
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.attribute.PosixFilePermissions
import java.util.concurrent.CompletableFuture
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

class GymPosixNativeTest(@param:TempDir private val scratch: Path) {
    private val bridge by lazy {
        assertInstanceOf(GymPosixLoadResult.Available::class.java, GymPosixSupport.load()).bridge
    }
    private val actor by lazy {
        val path = scratch.resolve("fake gym actor")
        val resource = "/native/gym-supervisor/${SeatdPlatform().key()}/fake_gym_actor"
        checkNotNull(javaClass.getResourceAsStream(resource)).use { Files.copy(it, path) }
        Files.setPosixFilePermissions(path, PosixFilePermissions.fromString(OWNER_DIR))
    }

    @Test
    fun `native support matches the host and rejects non Linux hosts without loading`() {
        val platform = SeatdPlatform()
        val supported = platform.linux && platform.key() != null
        assertEquals(supported, GymPosixSupport.isSupportedHost())
        if (supported) {
            assertInstanceOf(GymPosixLoadResult.Available::class.java, GymPosixSupport.load())
        } else {
            assertInstanceOf(GymPosixLoadResult.Unavailable::class.java, GymPosixSupport.load())
        }
    }

    @Test
    @EnabledOnOs(OS.LINUX)
    fun `direct exec replaces occupied fd five and passes only the supplied environment`() {
        val held = List(OPEN_FILES) { Files.newInputStream(Path.of("/dev/null")) }
        try {
            assertTrue(Files.exists(Path.of("/proc/self/fd/5")))
            val env = listOf("Z=literal $(no shell)", "A=🧪")
            started("inspect-env-fds", env).use { child ->
                assertTrue(child.pid > 0)
                assertEquals(
                    """{"fds":[0,1,2,5],"env":["A=🧪","Z=literal $(no shell)"]}""",
                    packet(child).decodeToString(),
                )
                assertEquals(GymPacketRecvResult.Eof, child.recvPacket())
                assertEquals(GymChildExit.Exited(0), child.waitExit())
            }
        } finally {
            held.forEach { it.close() }
        }
    }

    @Test
    @EnabledOnOs(OS.LINUX)
    fun `exec and chdir errors are synchronous and no path lookup or implicit shell is used`() {
        val argv = listOf("actor", "echo")
        val missing = GymSpawnResult.Failed(ENOENT)
        val env = listOf("PATH=$scratch")
        assertEquals(missing, bridge.spawnWithFd5(GymChildSpawnSpec(actor.fileName.toString(), argv, env)))
        val dir = scratch.resolve("missing").toString()
        assertEquals(missing, bridge.spawnWithFd5(GymChildSpawnSpec(actor.toString(), argv, env, dir)))
        val text = Files.writeString(scratch.resolve("plain"), "exit 0\n")
        Files.setPosixFilePermissions(text, PosixFilePermissions.fromString(OWNER_DIR))
        assertEquals(
            GymSpawnResult.Failed(ENOEXEC),
            bridge.spawnWithFd5(GymChildSpawnSpec(text.toString(), argv, emptyList())),
        )
    }

    @Test
    @EnabledOnOs(OS.LINUX)
    fun `maximum binary packet round trips exactly and invalid outbound lengths send nothing`() {
        started("echo").use { child ->
            val invalid = GymPacketSendResult.Failed(EINVAL)
            assertEquals(invalid, child.sendPacket(byteArrayOf()))
            assertEquals(invalid, child.sendPacket(ByteArray(LIMIT + 1)))
            val payload = ByteArray(LIMIT) { it.toByte() }
            assertEquals(GymPacketSendResult.Sent, child.sendPacket(payload))
            assertArrayEquals(payload, packet(child))
            assertEquals(GymChildExit.Exited(0), child.waitExit())
            assertEquals(GymPacketSendResult.PeerClosed, child.sendPacket(payload))
        }
    }

    @Test
    @EnabledOnOs(OS.LINUX)
    fun `oversized inbound packet never yields partial bytes`() {
        started("send-oversized").use { child ->
            assertEquals(GymPacketRecvResult.Truncated, child.recvPacket())
            assertEquals(GymPacketRecvResult.Eof, child.recvPacket())
        }
    }

    @Test
    @EnabledOnOs(OS.LINUX)
    fun `attached rights including truncated ancillary data are rejected without leaking descriptors`() {
        for (mode in listOf("send-scm-rights", "send-many-rights")) {
            started(mode).use { child ->
                val before = descriptorCount()
                val result = child.recvPacket()
                val after = descriptorCount()
                assertEquals(GymPacketRecvResult.AncillaryRejected, result)
                assertEquals(before, after)
                assertEquals(GymPacketRecvResult.Eof, child.recvPacket())
            }
        }
    }

    @Test
    @EnabledOnOs(OS.LINUX)
    fun `wake unblocks a quiet receive without terminating the actor`() {
        started(SLEEP).use { child ->
            val entered = CountDownLatch(1)
            val pending = CompletableFuture.supplyAsync {
                entered.countDown()
                child.recvPacket()
            }
            assertTrue(entered.await(DEADLINE_SECONDS, TimeUnit.SECONDS))
            assertFalse(pending.isDone)
            assertTrue(child.wake())
            assertEquals(GymPacketRecvResult.Woken, pending.get(DEADLINE_SECONDS, TimeUnit.SECONDS))
            assertEquals(GymChildExit.Running, child.tryWaitExit())
            assertEquals(GymChildExit.Running, child.waitExit(1))
            assertTrue(child.signalTerm())
            assertEquals(GymChildExit.Signaled(SIGTERM), child.waitExit(DEADLINE_MS))
            assertFalse(child.signalKill())
        }
    }

    @Test
    @EnabledOnOs(OS.LINUX)
    fun `socket close delivers EOF and final close reaps a live actor exactly once`() {
        started(SLEEP).use { child ->
            child.closeSocket()
            child.closeSocket()
            assertEquals(GymChildExit.Exited(0), child.waitExit(DEADLINE_MS))
            assertFalse(child.wake())
        }
        started(SLEEP).use { child ->
            val exit = CompletableFuture.supplyAsync { child.waitExit() }
            assertTrue(child.signalKill())
            assertEquals(GymChildExit.Signaled(SIGKILL), exit.get(DEADLINE_SECONDS, TimeUnit.SECONDS))
        }
        val live = started(SLEEP)
        live.use { assertEquals(GymChildExit.Running, it.tryWaitExit()) }
        assertFalse(Files.exists(Path.of("/proc/${live.child.pid}")))
        live.child.close()
    }

    @Test
    @EnabledOnOs(OS.LINUX)
    fun `evidence is private synced LF text and refuses existing files and symlinks`() {
        val path = scratch.resolve("evidence/out.jsonl")
        val opened = assertInstanceOf(GymEvidenceFileResult.Opened::class.java, bridge.openPrivateEvidenceFile(path))
        opened.use { file ->
            assertEquals(OWNER_DIR, PosixFilePermissions.toString(Files.getPosixFilePermissions(path.parent)))
            assertEquals(OWNER_FILE, PosixFilePermissions.toString(Files.getPosixFilePermissions(path)))
            assertEquals(GymFileWriteResult.Success, file.writeLine("{}"))
            assertEquals(GymFileWriteResult.Failed(EINVAL), file.writeLine("bad\nrecord"))
            assertEquals(GymFileWriteResult.Success, file.writeLine("""{"a":1}"""))
            assertEquals(GymFileWriteResult.Success, file.sync())
        }
        assertEquals(GymEvidenceFileResult.Failed(EEXIST), bridge.openPrivateEvidenceFile(path))
        val link = Files.createSymbolicLink(path.resolveSibling("link"), path)
        assertEquals(GymEvidenceFileResult.Failed(ELOOP), bridge.openPrivateEvidenceFile(link))
        assertEquals("{}\n{\"a\":1}\n", Files.readString(path))
    }

    @Test
    @EnabledOnOs(OS.LINUX)
    fun `a shared or symlinked evidence directory is refused and never tightened`() {
        val dir = Files.createDirectory(scratch.resolve("existing"))
        val permissions = PosixFilePermissions.fromString("rwxr-xr-x")
        Files.setPosixFilePermissions(dir, permissions)
        val path = dir.resolve("out")
        assertEquals(GymEvidenceFileResult.Failed(EACCES), bridge.openPrivateEvidenceFile(path))
        assertEquals(permissions, Files.getPosixFilePermissions(dir))
        Files.setPosixFilePermissions(dir, PosixFilePermissions.fromString(OWNER_DIR))
        val alias = Files.createSymbolicLink(scratch.resolve("alias"), dir)
        assertInstanceOf(GymEvidenceFileResult.Failed::class.java, bridge.openPrivateEvidenceFile(alias.resolve("out")))
        assertFalse(Files.exists(path))
    }

    @Test
    @EnabledOnOs(OS.LINUX)
    fun `key bytes must come from a private regular file within the size bound`() {
        val key = scratch.resolve("key")
        assertEquals(GymKeyFileResult.Failed(ENOENT), bridge.readPrivateKeyFile(key))
        val bytes = ByteArray(MAX_KEY) { it.toByte() }
        Files.write(key, bytes)
        for (mode in listOf(OWNER_FILE, "r--------")) {
            Files.setPosixFilePermissions(key, PosixFilePermissions.fromString(mode))
            val loaded = assertInstanceOf(GymKeyFileResult.Read::class.java, bridge.readPrivateKeyFile(key))
            assertArrayEquals(bytes, loaded.bytes)
        }
        val link = Files.createSymbolicLink(scratch.resolve("link"), key)
        assertEquals(GymKeyFileResult.Failed(ELOOP), bridge.readPrivateKeyFile(link))
        Files.setPosixFilePermissions(key, PosixFilePermissions.fromString("rw-r--r--"))
        assertEquals(GymKeyFileResult.Failed(EACCES), bridge.readPrivateKeyFile(key))
        Files.setPosixFilePermissions(key, PosixFilePermissions.fromString(OWNER_FILE))
        for (size in listOf(0, MAX_KEY + 1)) {
            Files.write(key, ByteArray(size))
            assertEquals(GymKeyFileResult.Failed(EINVAL), bridge.readPrivateKeyFile(key))
        }
        assertEquals(GymKeyFileResult.Failed(EACCES), bridge.readPrivateKeyFile(scratch))
    }

    private fun started(mode: String, env: List<String> = emptyList()): GymSpawnResult.Started {
        val spec = GymChildSpawnSpec("./${actor.fileName}", listOf("actor", mode), env, scratch.toString())
        return assertInstanceOf(GymSpawnResult.Started::class.java, bridge.spawnWithFd5(spec))
    }

    private fun packet(child: GymNativeChild): ByteArray =
        assertInstanceOf(GymPacketRecvResult.Packet::class.java, child.recvPacket()).bytes

    private fun descriptorCount(): Long = Files.list(Path.of("/proc/self/fd")).use { it.count() }
}

private const val OWNER_DIR = "rwx------"
private const val OWNER_FILE = "rw-------"
private const val SLEEP = "sleep-until-term"

// why: fill any low descriptor holes, including fd 5, before spawning.
private const val OPEN_FILES = 8

// why: the maximum allowed wire record.
private const val LIMIT = 16_384

// why: keys may occupy at most 4 KiB.
private const val MAX_KEY = 4096

// why: fail a stuck signal/wake test rather than parking the worker indefinitely.
private const val DEADLINE_SECONDS = 5L

// why: child exit uses millisecond deadlines.
private const val DEADLINE_MS = DEADLINE_SECONDS * 1000

// why: Linux errno for a missing executable, directory or key.
private const val ENOENT = 2

// why: Linux errno for an executable without a recognized binary format or interpreter.
private const val ENOEXEC = 8

// why: Linux errno for a file or directory that is not private.
private const val EACCES = 13

// why: Linux errno for a no-clobber collision.
private const val EEXIST = 17

// why: Linux errno for a refused symlink.
private const val ELOOP = 40

// why: Linux signal number for graceful termination.
private const val SIGTERM = 15

// why: Linux signal number for forced termination.
private const val SIGKILL = 9
