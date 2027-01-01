package splice.core.testing

import org.junit.jupiter.api.AfterAll
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Assumptions.assumeFalse
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.TestInstance
import org.junit.jupiter.api.io.TempDir
import splice.core.util.Cancellables
import splice.core.util.HandledFailures
import splice.core.util.LogSink
import java.net.BindException
import java.net.DatagramSocket
import java.net.InetAddress
import java.net.ServerSocket
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.attribute.PosixFilePermission
import java.nio.file.attribute.PosixFilePermissions
import java.util.concurrent.TimeUnit

@TestInstance(TestInstance.Lifecycle.PER_CLASS)
class TestPortsTest {
    private val used = mutableListOf<Int>()

    // These tests need absent lock files, so the normal reservation cannot own the fixtures.
    // Claim a whole aligned block with one UDP socket before checking for files. Keep it until
    // after cleanup, so a concurrent suite cannot create (or delete) another suite's files.
    private val blocks = mutableListOf<DatagramSocket>()

    private fun unlockedRun(count: Int): Int {
        val width = 3
        require(count in 1..width)
        for (first in (1_100 until 2_900 step width).shuffled()) {
            val claim = try {
                DatagramSocket(first, InetAddress.getByName("127.0.0.1"))
            } catch (taken: BindException) {
                HandledFailures.record("test_ports.fixture_block_taken", taken, LogSink {})
                continue
            }
            val ports = first until first + count
            if (ports.all { Files.notExists(TestPorts.lockFile(it)) && !TestPorts.listening(it) }) {
                blocks += claim
                used += ports
                return first
            }
            claim.close()
        }
        error("No unclaimed test lock block for $count ports")
    }

    @AfterAll
    fun deleteLockFiles() {
        try {
            used.forEach { Files.deleteIfExists(TestPorts.lockFile(it)) }
        } finally {
            blocks.forEach { it.close() }
        }
    }

    @Test
    fun `single ports and runs leave the upper half of the band to tool workers`() {
        val range = Path.of("/proc/sys/net/ipv4/ip_local_port_range")
        val text = if (Files.exists(range)) Files.newBufferedReader(range).use { it.readLine() } else "32768"
        val limit = text.trim().split(Regex("\\s+")).first().toInt()
        val floor = if (limit >= 21_000) 20_000 else 4_000
        val band = floor until (floor + limit) / 2
        val first = TestPorts.reserveRun(2)
        for (port in listOf(first, first + 1, TestPorts.reserve())) {
            ServerSocket(port).use { assertTrue(it.localPort in band, "reserved $port outside JVM band $band") }
        }
    }

    private fun unlockedPort(): Int = unlockedRun(1)

    @Test
    fun `a lock file a reservation makes is writable by every user, so another account can lock it`() {
        val port = TestPorts.reserveFrom(listOf(unlockedPort()).iterator())

        val permissions = Files.getPosixFilePermissions(TestPorts.lockFile(port))

        assertTrue(PosixFilePermission.GROUP_WRITE in permissions, "$permissions")
        assertTrue(PosixFilePermission.OTHERS_WRITE in permissions, "$permissions")
    }

    @Test
    fun `RED a lock file this user cannot write is another user's reservation, so its port is taken`() {
        assumeFalse(System.getProperty("user.name") == "root", "root writes any file")
        val port = unlockedPort()
        val file = TestPorts.lockFile(port)
        Files.createFile(file, PosixFilePermissions.asFileAttribute(PosixFilePermissions.fromString("r--r--r--")))
        try {
            val thrown = assertThrows(IllegalStateException::class.java) {
                TestPorts.reserveFrom(listOf(port).iterator())
            }
            assertEquals("no free test port among the candidates", thrown.message)
        } finally {
            Files.delete(file)
        }
    }

    @Test
    fun `RED a run that meets a taken port gives back the ports it had reserved`() {
        val first = unlockedRun(3)
        TestPorts.reserveFrom(listOf(first + 2).iterator())

        // The run from first + 1 reserves that port, then meets the taken one; the run from first needs it back.
        assertEquals(first, TestPorts.reserveRunFrom(listOf(first + 1, first).iterator(), 2))
    }

    @Test
    fun `RED a run that fills its band is found, and one that does not fit is refused`() {
        val first = unlockedRun(2)

        assertEquals(first, TestPorts.reserveRunIn(first, first + 2, 2))
        assertThrows(IllegalArgumentException::class.java) { TestPorts.reserveRunIn(first, first + 2, 3) }
        assertThrows(IllegalArgumentException::class.java) { TestPorts.reserveRunFrom(listOf(first).iterator(), 0) }
        assertThrows(IllegalArgumentException::class.java) { TestPorts.reserveRunFrom(listOf(65_535).iterator(), 2) }
    }

    @Test
    fun `RED a port reserved here is taken in a JVM with another temporary directory`(@TempDir tmp: Path) {
        val port = TestPorts.reserveFrom(listOf(unlockedPort()).iterator())
        val output = tmp.resolve("child.out")
        val child = ProcessBuilder(
            ProcessHandle.current().info().command().orElse("java"),
            "-Djava.io.tmpdir=$tmp",
            "-cp",
            System.getProperty("java.class.path"),
            ReserveInAnotherJvm::class.java.name,
            "$port",
        ).redirectErrorStream(true).redirectOutput(output.toFile()).start()
        try {
            assertTrue(child.waitFor(60, TimeUnit.SECONDS), "the child JVM ran past 60 s")
        } finally {
            child.destroyForcibly()
        }
        assertEquals("taken: no free test port among the candidates", Files.readAllLines(output).last())
    }
}

/** Another test JVM on this machine: says whether it could reserve the port it is given. */
internal object ReserveInAnotherJvm {
    @JvmStatic
    fun main(args: Array<String>) {
        val port = args.single().toInt()
        val said = Cancellables.runCatchingBestEffort { TestPorts.reserveFrom(listOf(port).iterator()) }
            .fold(onSuccess = { "reserved" }, onFailure = { "taken: ${it.message}" })
        println(said)
    }
}
