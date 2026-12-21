package splice.core.testing

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Assumptions.assumeFalse
import org.junit.jupiter.api.Test
import java.nio.file.Files
import java.nio.file.attribute.PosixFilePermission
import java.nio.file.attribute.PosixFilePermissions

class TestPortsTest {

    /** A port in the band whose lock file no JVM on this machine has made yet, and that nothing listens on. */
    private fun unlockedPort(): Int =
        (20_000 until 30_000).shuffled().first { port ->
            Files.notExists(TestPorts.lockFile(port)) && !TestPorts.listening(port)
        }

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
}
