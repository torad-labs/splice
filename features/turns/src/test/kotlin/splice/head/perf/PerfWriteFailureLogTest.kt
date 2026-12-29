// A request log that cannot be written is said once and not at every turn. Each turn's row is first taken by the file
// lane and then written, and the lane taking a row used to end the streak of failed writes: on a full disk every turn
// wrote the same warning again. The streak ends when a row is on disk.
package splice.head.perf

import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import splice.core.util.LogSink
import splice.head.BookedHead
import splice.head.headDeps
import splice.head.withBookedHead
import splice.storage.io.AsyncFileIo
import java.nio.file.Files
import java.nio.file.Path
import java.util.concurrent.CopyOnWriteArrayList
import kotlin.time.Duration.Companion.milliseconds

class PerfWriteFailureLogTest {
    @Test
    fun `a request log that cannot be written is said once until a row is written again`(
        @TempDir tmp: Path,
    ) = runBlocking<Unit> {
        // A folder under the log's name: every write to it fails.
        val file = Files.createDirectory(tmp.resolve("perf.jsonl"))
        val said = CopyOnWriteArrayList<String>()
        val failures = { said.count { "failed to write a turn row" in it } }
        val books = PerfStats(file, log = LogSink { said += it })
        val deps = headDeps(tmp)
        withBookedHead(deps.copy(stores = deps.stores.copy(perfStats = books))) {
            repeat(3) { settledTurn(books) }
            assertEquals(1, failures(), "three turns in a row, none written: $said")

            Files.delete(file)
            settledTurn(books)
            assertEquals(1, Files.readAllLines(file).size, "the log takes rows again")

            Files.delete(file)
            Files.createDirectory(file)
            settledTurn(books)
            assertEquals(2, failures(), "writing stopped working again, which is news: $said")
        }
    }

    /** One turn, returned from once its row was written or failed to be. */
    private suspend fun BookedHead.settledTurn(books: PerfStats) {
        val before = settled(books)
        turn()
        while (settled(books) == before) delay(20.milliseconds)
        AsyncFileIo.drain()
    }

    private fun settled(books: PerfStats): Long = books.sink.status().let { it.written + it.failed }
}
