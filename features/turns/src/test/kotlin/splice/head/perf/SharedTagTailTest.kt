// A session's status line reads that session's own turns. Splice prints the first 8 characters of a session's id as its
// tag, and sessions started within about a minute of each other share it. The status line looked its turns up by the
// tag, so it showed what both sessions had used and cost, while the row of each turn also names the whole id.
package splice.head.perf

import kotlinx.coroutines.runBlocking
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import splice.head.headDeps
import splice.head.scripted.ClientRequest
import splice.head.withBookedHead
import java.nio.file.Files
import java.nio.file.Path

// Two sessions that started in the same minute.
private const val FIRST_OF_TAG = "019b6a10-1c2d-7e5f-8a9b-0c1d2e3f4a5b"
private const val SECOND_OF_TAG = "019b6a10-9f8e-7d6c-8b5a-4f3e2d1c0b9a"

class SharedTagTailTest {
    @Test
    fun `two sessions that share a tag each read their own turns`(@TempDir tmp: Path) = runBlocking {
        val file = tmp.resolve("perf.jsonl")
        // A turn from before rows named the whole id: its tag is all that says whose it was.
        Files.writeString(file, """{"ts":1000,"model":"m","outcome":"ok","session":"${FIRST_OF_TAG.take(8)}"}""" + "\n")

        withBookedHead(headDeps(tmp)) {
            turn(ClientRequest(session = FIRST_OF_TAG))
            turn(ClientRequest(session = SECOND_OF_TAG))
            turn(ClientRequest(session = FIRST_OF_TAG))
        }

        val books = PerfStats(file)
        assertEquals(3, books.sessionTail(FIRST_OF_TAG).turns.size, "its two turns and the older one")
        assertEquals(2, books.sessionTail(SECOND_OF_TAG).turns.size, "its one turn and the older one")
        assertEquals(4, books.sessionTail(FIRST_OF_TAG.take(8)).turns.size, "the tag alone still names every turn")
    }
}
