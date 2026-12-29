// A release staged into a folder that is in use: everything else in it stays, the release before it goes, and what is
// left passes the check a person downloading a release runs.
package splice.release

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.nio.file.Files
import java.nio.file.Path

private const val CHECK = "if command -v sha256sum >/dev/null; then sha256sum -c sha256sums.txt; " +
    "else shasum -a 256 -c sha256sums.txt; fi"

class ReleaseFolderTest {
    @TempDir
    lateinit var tmp: Path

    private val folder: Path get() = tmp.resolve("shared")

    private fun stage(vararg assets: Pair<String, String>) {
        val built = Files.createDirectories(tmp.resolve("built"))
        val sources = assets.associate { (name, text) -> name to Files.writeString(built.resolve(name), text).toFile() }
        ReleaseFolder(folder.toFile()).stage(sources, executable = setOf("splice-launch"))
    }

    private fun held(): Set<String> = Files.walk(folder).use { files ->
        files.filter(Files::isRegularFile).map { folder.relativize(it).toString() }.toList().toSet()
    }

    @Test
    fun `a release replaces the one before it and leaves every other file in the folder`() {
        Files.createDirectories(folder.resolve("photos"))
        Files.writeString(folder.resolve("photos/one.txt"), "a person's own")
        Files.writeString(folder.resolve("notes.txt"), "a person's own")

        stage("splice.jar" to "first", "splice-launch" to "first", "seatd-1.tar.gz" to "first")
        stage("splice.jar" to "second", "splice-launch" to "second", "seatd-2.tar.gz" to "second")

        val release = setOf("splice.jar", "splice-launch", "seatd-2.tar.gz", "sha256sums.txt")
        assertEquals(release + setOf("photos/one.txt", "notes.txt"), held())
        val check = ProcessBuilder("sh", "-c", CHECK).directory(folder.toFile()).redirectErrorStream(true).start()
        val said = check.inputStream.readBytes().decodeToString()
        assertEquals(0, check.waitFor(), said)
        assertEquals("second", Files.readString(folder.resolve("splice.jar")))
        assertTrue(Files.isExecutable(folder.resolve("splice-launch")))
    }

    @Test
    fun `another program's list of sums is no list of what to remove`() {
        Files.createDirectories(folder)
        Files.writeString(folder.resolve("backup.tar"), "a person's own")
        Files.writeString(folder.resolve("sha256sums.txt"), "${"0".repeat(64)}  backup.tar\n")

        stage("splice.jar" to "first", "splice-launch" to "first")

        val check = ProcessBuilder("sh", "-c", CHECK).directory(folder.toFile()).redirectErrorStream(true).start()
        val said = check.inputStream.readBytes().decodeToString()
        assertEquals(0, check.waitFor(), said)
        assertEquals("a person's own", Files.readString(folder.resolve("backup.tar")))
    }
}
