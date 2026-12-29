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
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.attribute.PosixFilePermission
import java.nio.file.attribute.PosixFilePermissions
import java.util.concurrent.TimeUnit

@TestInstance(TestInstance.Lifecycle.PER_CLASS)
class TestPortsTest {
    private val used = mutableListOf<Int>()

    /** The first of [count] consecutive ports that have no lock file and that nothing listens on. They lie below every
     *  band a reservation draws from: lock files stay on a machine, so a build machine runs out of unlocked ports there. */
    private fun unlockedRun(count: Int): Int = (1_100 until 2_900).shuffled().first { first ->
        (first until first + count).all { Files.notExists(TestPorts.lockFile(it)) && !TestPorts.listening(it) }
    }.also { first -> used += first until first + count }

    @AfterAll
    fun deleteLockFiles() {
        used.forEach { Files.deleteIfExists(TestPorts.lockFile(it)) }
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
