package splice.desktop

import checks.Checks
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.condition.EnabledOnOs
import org.junit.jupiter.api.condition.OS
import org.junit.jupiter.api.io.TempDir
import splice.modes.api.ModeCatalogReader
import java.net.URLClassLoader
import java.nio.file.Files
import java.nio.file.Path
import java.util.zip.ZipFile

@EnabledOnOs(OS.LINUX)
internal class DesktopPeerModTest {
    @Test
    fun `project mail binds to a live selected chat and isolates inbox acknowledgements`() {
        Checks.fixtures(emptyArray())
    }

    @Test
    fun `the archive carries a Cowork command that starts, and offers chats mail alone`(@TempDir dir: Path) {
        val archive = Path.of(System.getProperty("splice.desktopPeersJar"))
        ZipFile(archive.toFile()).use { zip ->
            for (entry in zip.entries().asSequence().filter { !it.isDirectory && it.name.startsWith("cowork/") }) {
                val file = dir.resolve(entry.name)
                Files.createDirectories(file.parent)
                zip.getInputStream(entry).use { Files.copy(it, file) }
            }
        }
        val command = ProcessBuilder("bun", dir.resolve("cowork/main.ts").toString(), "features").start()
        val said = command.inputStream.bufferedReader().readText()
        assertEquals(0, command.waitFor(), command.errorStream.bufferedReader().readText())
        assertTrue("bridge-now" in said && "link" in said, said)

        val offered = URLClassLoader(arrayOf(archive.toUri().toURL()), javaClass.classLoader).use { loader ->
            checkNotNull(ModeCatalogReader(loader).read().mode("desktoppeers"))
        }
        assertEquals(listOf("mail"), offered.tools.map { it.name })
        assertEquals(emptyList<Any>(), offered.resources)
        assertEquals(emptyList<Any>(), offered.handler.routes)
    }
}
