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

    private val archive = Path.of(System.getProperty("splice.desktopPeersJar"))

    private fun unpack(dir: Path) {
        ZipFile(archive.toFile()).use { zip ->
            for (entry in zip.entries().asSequence().filter { !it.isDirectory && it.name.startsWith("cowork/") }) {
                val file = dir.resolve(entry.name)
                Files.createDirectories(file.parent)
                zip.getInputStream(entry).use { Files.copy(it, file) }
            }
        }
    }

    @Test
    fun `signed phone replies reach resting and working chats with the packaged helper`(@TempDir dir: Path) {
        unpack(dir)
        for (path in listOf("cowork/phone.test.ts", "cowork/test/desktop.js")) {
            val file = dir.resolve(path)
            Files.createDirectories(file.parent)
            checkNotNull(javaClass.getResourceAsStream("/$path")).use { Files.copy(it, file) }
        }
        val check = ProcessBuilder("bun", "test", "phone.test.ts")
            .directory(dir.resolve("cowork").toFile())
            .redirectErrorStream(true)
            .start()
        val result = check.inputStream.bufferedReader().readText()
        assertEquals(0, check.waitFor(), result)
    }

    @Test
    fun `the archive carries a Cowork command that starts, and offers chats mail alone`(@TempDir dir: Path) {
        unpack(dir)
        val command = ProcessBuilder("bun", dir.resolve("cowork/main.ts").toString(), "features").start()
        val said = command.inputStream.bufferedReader().readText()
        assertEquals(0, command.waitFor(), command.errorStream.bufferedReader().readText())
        assertTrue("bridge-now" in said && "link" in said && "phone-at-rest" in said, said)

        val hold = ProcessBuilder("bun", dir.resolve("cowork/key-hold.ts").toString(), "check")
            .apply { environment()["SPLICE_KEY_HOLD_DEVICES"] = "/dev/null" }
            .start()
        assertEquals("unavailable", hold.inputStream.bufferedReader().readText().trim())
        assertEquals(1, hold.waitFor(), hold.errorStream.bufferedReader().readText())

        val offered = URLClassLoader(arrayOf(archive.toUri().toURL()), javaClass.classLoader).use { loader ->
            checkNotNull(ModeCatalogReader(loader).read().mode("desktoppeers"))
        }
        assertEquals(listOf("mail"), offered.tools.map { it.name })
        assertEquals(emptyList<Any>(), offered.resources)
        assertEquals(emptyList<Any>(), offered.handler.routes)
    }
}
