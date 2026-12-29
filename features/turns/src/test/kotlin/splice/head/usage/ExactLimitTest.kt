// The tokens a provider says are left are kept as it said them. They were written whole and read back through a number
// that holds only about sixteen digits, so a large one came back as its neighbour.
package splice.head.usage

import kotlinx.coroutines.runBlocking
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import splice.head.headDeps
import splice.head.scripted.reply
import splice.head.withBookedHead
import java.nio.file.Path

/** One past the largest run of whole numbers a Double can hold. */
private const val LEFT = 9_007_199_254_740_993L

class ExactLimitTest {
    @Test
    fun `a limit reads back as the number the provider sent`(@TempDir tmp: Path) = runBlocking {
        withBookedHead(headDeps(tmp)) {
            provider.script(
                reply {
                    header("x-ratelimit-limit-tokens", Long.MAX_VALUE.toString())
                    header("x-ratelimit-remaining-tokens", LEFT.toString())
                    responsesAnswer("Done.")
                },
            )
            turn()
        }

        val kept = UsageStore(tmp.resolve("usage.json"), tmp.resolve("ratelimit.json")).readRateLimit()
        assertEquals(Long.MAX_VALUE, kept?.limitTokens)
        assertEquals(LEFT, kept?.remainingTokens)
    }
}
