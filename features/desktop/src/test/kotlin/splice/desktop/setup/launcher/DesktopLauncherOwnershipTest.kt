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
    fun `a new claimant survives Linux launcher publication and recovery`(@TempDir home: Path) {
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
    }

    @Test
    fun `a published launcher stands when the one it replaced cannot be deleted`(@TempDir home: Path) {
        val target = home.resolve("launcher.desktop")
        Files.writeString(target, "# Managed by splice\nExec=old\n")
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
