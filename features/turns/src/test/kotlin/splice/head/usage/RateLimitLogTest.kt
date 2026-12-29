// A head's usage store is given the log its troubles go to. Those of the rate-limit file went to the daemon's own log
// instead: whoever read the head's log saw nothing when that file could not be read or written.
package splice.head.usage

import kotlinx.coroutines.runBlocking
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import splice.core.util.LogSink
import splice.head.headDeps
import splice.head.scripted.reply
import splice.head.withBookedHead
import java.nio.file.Files
import java.nio.file.Path
import java.util.concurrent.CopyOnWriteArrayList

class RateLimitLogTest {
    @Test
    fun `a rate-limit file that can be neither read nor written is said in the head's log`(
        @TempDir tmp: Path,
    ) = runBlocking {
        // A folder with something in it under the file's name: reading it fails, and nothing can be moved over it.
        val file = Files.createDirectory(tmp.resolve("ratelimit.json"))
        Files.writeString(file.resolve("kept"), "")
        val said = CopyOnWriteArrayList<String>()
        val store = UsageStore(tmp.resolve("usage.json"), file, log = LogSink { said += it })
        val deps = headDeps(tmp)

        assertEquals(null, store.readRateLimit())
        withBookedHead(deps.copy(stores = deps.stores.copy(usageStore = store))) {
            provider.script(
                reply {
                    header("x-ratelimit-limit-tokens", "5000")
                    responsesAnswer("Done.")
                },
            )
            turn()
        }

        assertEquals(1, said.count { "ratelimit.json unreadable" in it }, "$said")
        assertEquals(1, said.count { "ratelimit flush FAILED" in it }, "$said")
    }
}
