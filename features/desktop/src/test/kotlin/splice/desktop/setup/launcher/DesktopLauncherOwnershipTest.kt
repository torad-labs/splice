package splice.desktop.setup.launcher

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.io.IOException
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.StandardOpenOption
import java.nio.file.attribute.PosixFilePermissions

class DesktopLauncherOwnershipTest {
    @Test
    fun `whatever took the launcher's place stays there, a stranger's file or splice's new one`(@TempDir home: Path) {
        val target = home.resolve("launcher.desktop")
        val original = "# Managed by splice\nExec=old\n"
        Files.writeString(target, original)
        val failure = assertThrows(IOException::class.java) {
            MacAppRetirement.displaceManagedDesktop(target) {
                Files.writeString(target, "new owner", StandardOpenOption.CREATE_NEW)
                Files.createLink(target, Files.createFile(home.resolve("new-launcher")))
            }
        }
        assertEquals("new owner", Files.readString(target))
        val saved = Files.list(home).use { paths ->
            paths.toList().single { it.fileName.toString().startsWith(".splice-desktop-retire-") }
        }
        assertEquals(original, Files.readString(saved))
        assertTrue(failure.message.orEmpty().contains(saved.toString()))

        // The new launcher is in place, and the one it replaced cannot be deleted.
        Files.writeString(target, original)
        val published = try {
            MacAppRetirement.displaceManagedDesktop(target) {
                Files.writeString(target, "# Managed by splice\nExec=new\n", StandardOpenOption.CREATE_NEW)
                Files.setPosixFilePermissions(home, PosixFilePermissions.fromString("r-xr-xr-x"))
            }
        } finally {
            Files.setPosixFilePermissions(home, PosixFilePermissions.fromString("rwxr-xr-x"))
        }
        assertTrue(published)
        assertEquals("# Managed by splice\nExec=new\n", Files.readString(target))
    }
}
