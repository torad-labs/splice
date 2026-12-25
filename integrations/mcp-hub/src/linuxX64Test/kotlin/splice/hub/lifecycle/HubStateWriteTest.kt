@file:OptIn(ExperimentalForeignApi::class)

package splice.hub.lifecycle

import kotlinx.cinterop.ExperimentalForeignApi
import kotlinx.cinterop.cstr
import kotlinx.cinterop.memScoped
import kotlinx.cinterop.toKString
import platform.posix.mkdtemp
import platform.posix.rmdir
import platform.posix.unlink
import splice.hub.io.Ids
import splice.hub.replace.CheckpointOutcome
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotEquals
import kotlin.test.assertNotNull

class HubStateWriteTest {
    @Test
    fun committedStateIsWrittenAgainOnlyOnceItChanged() {
        val dir = memScoped {
            checkNotNull(mkdtemp("/tmp/splice-hub-state-XXXXXX".cstr.getPointer(this))).toKString()
        }
        val state = "$dir/front.json"
        try {
            val files = HubFiles(dir)
            assertEquals(CheckpointOutcome.COMMITTED, files.writeState("""{"v":1}"""))
            // Each write renames a new file into place, so the file's identity tells a write from none.
            val first = assertNotNull(Ids.socket(state))

            assertEquals(CheckpointOutcome.COMMITTED, files.writeState("""{"v":1}"""))
            assertEquals(first, Ids.socket(state))

            assertEquals(CheckpointOutcome.COMMITTED, files.writeState("""{"v":2}"""))
            assertNotEquals(first, Ids.socket(state))
            assertEquals("""{"v":2}""", files.loadState().toString())
        } finally {
            unlink(state)
            rmdir(dir)
        }
    }
}
