// NEW: pin integrity and portable daemon ownership are tested without process filesystem dependencies.
package splice.codemode

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.io.IOException
import java.nio.file.Files
import java.nio.file.Path

class WorkerArtifactPinsTest {
    @Test
    fun `unsupported and cross-filesystem links copy the opened archive`(@TempDir root: Path) {
        val source = Files.writeString(root.resolve("source.jar"), "original")
        val failures = listOf(IOException("cross-device link"), UnsupportedOperationException("no hardlinks"))
        failures.forEachIndexed { index, failure ->
            val pins = WorkerArtifactPins(
                root.resolve("state-$index"),
                link = WorkerArchiveLink { _, _ -> throw failure },
            )
            val pinned = pins.pin(source)
            assertEquals("original", Files.readString(pinned))
            assertFalse(Files.isSameFile(source, pinned))
        }
    }
}
