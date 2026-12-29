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
import kotlin.test.assertFalse
import kotlin.test.assertNotEquals
import kotlin.test.assertNotNull

class HubStateWriteTest {
    private val dir = memScoped {
        checkNotNull(mkdtemp("/tmp/splice-hub-state-XXXXXX".cstr.getPointer(this))).toKString()
    }
    private val state = "$dir/front.json"
    private val files = HubFiles(dir)

    @Test
    fun aStateTheFrontCouldNotReadBackIsRefusedAndTheLastOneKept() {
        try {
            assertEquals(CheckpointOutcome.COMMITTED, files.writeState(FIRST_STATE))

            val tooLarge = "{}" + " ".repeat(MAX_HUB_FILE_BYTES)
            assertEquals(CheckpointOutcome.NOT_COMMITTED, files.writeState(tooLarge))
            assertFalse(files.saveExec(tooLarge))
            assertEquals(FIRST_STATE, files.loadState().toString())
        } finally {
            unlink(state)
            unlink(files.execPath())
            rmdir(dir)
        }
    }

    @Test
    fun committedStateIsWrittenAgainOnlyOnceItChanged() {
        try {
            assertEquals(CheckpointOutcome.COMMITTED, files.writeState(FIRST_STATE))
            // Each write renames a new file into place, so the file's identity tells a write from none.
            val first = assertNotNull(Ids.socket(state))

            assertEquals(CheckpointOutcome.COMMITTED, files.writeState(FIRST_STATE))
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

private const val FIRST_STATE = """{"v":1}"""
