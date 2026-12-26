package splice.app

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import splice.core.util.EnvReader
import java.nio.file.Files
import java.nio.file.Path

class LifecycleWiringStartTest {
    // `splice start` on a splice.toml that cannot be read: nothing is started at a guessed default port, nothing is
    // written, and the daemon this process then runs reads the same file and refuses it with every finding.
    @Test
    fun `start on an unreadable config hands the refusal to the daemon and installs nothing`(@TempDir home: Path) {
        val config = Files.writeString(home.resolve("splice.toml"), "[daemon]\ncontrol_port = \"not a port\"\n")
        val vars = mapOf("HOME" to home.toString(), "SPLICE_CONFIG" to config.toString())

        assertNull(LifecycleWiring.startThroughUnit(EnvReader { vars[it] }))

        assertEquals(
            listOf("splice.toml"),
            Files.list(home).use { files -> files.map { it.fileName.toString() }.toList() },
        )
    }
}
