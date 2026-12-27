// NEW: a folder's cleanup waits for the writes under that folder and for no other write on the shared lane.
package splice.head

import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import splice.storage.io.AsyncFileIo
import java.nio.file.Path

class HeadFileWriteCleanupTest {
    @Test
    fun `cleanup of a folder waits for a delayed write that names a place under it`(@TempDir root: Path) {
        assertTrue(AsyncFileIo.submit(delayMs = DELAY_MS, owner = root.resolve("store")) {})
        HeadFileWriteCleanup().awaitWrites(root)
        assertTrue(AsyncFileIo.pendingUnder(root).count == 0, "the delayed write ran before the folder could go")
    }

    private companion object {
        const val DELAY_MS = 200L
    }
}
