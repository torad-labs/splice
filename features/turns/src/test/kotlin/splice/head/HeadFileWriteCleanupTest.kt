// NEW: a folder's cleanup waits for the writes under that folder and for no other write on the shared lane.
package splice.head

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import splice.storage.io.AsyncFileIo
import java.nio.file.Files
import java.nio.file.Path

class HeadFileWriteCleanupTest {
    @Test
    fun `cleanup of a folder runs a delayed write that names a place under it, without waiting its delay out`(
        @TempDir root: Path,
    ) {
        val written = root.resolve("store")
        assertTrue(AsyncFileIo.submit(delayMs = LONG_DELAY_MS, owner = written) { Files.writeString(written, "saved") })
        HeadFileWriteCleanup().awaitWrites(root)
        assertEquals("saved", Files.readString(written), "the delayed write ran before the folder could go")
    }

    private companion object {
        const val LONG_DELAY_MS = 60_000L
    }
}
