// V4-37 — the rate card, the arithmetic, and the resolution order it is read through.
//
// The numbers in the hand-worked test are REAL, not invented: they are the 67-turn totals measured
// off the live claude-deepseek-perf.jsonl that produced the operator's report (fresh input 305460,
// cache read 6911360, output 46897). At DeepSeek's off-peak flash card the sum is 0.09469128 USD —
// the same figure the report rounded to 0.09 — while the Anthropic Sonnet card the CLIENT applies
// gives 3.69. That 20x is the bug, and pinning this arithmetic is what keeps a rate edit from
// silently reintroducing it.
package splice.core.model

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Test

class TokenCostTest {
    private val cost = TokenCost()

    private val deepSeekOffPeak = ModelRates(input = 0.15, cacheRead = 0.003, output = 0.60)

    /** The 67 turns the operator's report was measured from. */
    private val measuredSession = TokenBuckets(input = 305_460, cacheRead = 6_911_360, output = 46_897)

    @Test
    fun `the three buckets are separable so a swapped cache-read and cache-miss rate fails`() {
        // Each bucket priced ALONE. A swap of input/cacheRead changes every one of these numbers,
        // which is the failure mode the acceptance names.
        val perBucket = listOf(
            TokenBuckets(input = 1_000_000) to deepSeekOffPeak.input,
            TokenBuckets(cacheRead = 1_000_000) to deepSeekOffPeak.cacheRead,
            TokenBuckets(output = 1_000_000) to deepSeekOffPeak.output,
        )
        for ((buckets, rate) in perBucket) {
            assertEquals(
                rate,
                cost.of(buckets, deepSeekOffPeak),
                1e-9,
                "one million of one bucket prices at that bucket's own rate",
            )
        }
        // And on the REAL session, the parts price to the whole: no bucket is dropped, and none is
        // counted twice. Priced independently, then compared against the single-pass total.
        val inputOnly = cost.of(measuredSession.copy(cacheRead = 0, output = 0), deepSeekOffPeak)
        val readOnly = cost.of(measuredSession.copy(input = 0, output = 0), deepSeekOffPeak)
        val outOnly = cost.of(measuredSession.copy(input = 0, cacheRead = 0), deepSeekOffPeak)
        assertEquals(
            cost.of(measuredSession, deepSeekOffPeak),
            inputOnly + readOnly + outOnly,
            1e-9,
            "bucket contributions must sum to the one-pass total",
        )
    }

    @Test
    fun `cache-write bills at its own rate when declared and at the cache-miss rate when not`() {
        val write = TokenBuckets(cacheWrite = 1_000_000)
        val withoutBucket = ModelRates(input = 0.08, cacheRead = 0.008, output = 0.28)
        assertEquals(
            0.08,
            cost.of(write, withoutBucket),
            1e-9,
            "no declared cache-write bucket bills conservatively as a miss",
        )
        val withBucket = withoutBucket.copy(cacheWrite = 0.20)
        assertEquals(0.20, cost.of(write, withBucket), 1e-9, "a declared bucket bills at its own rate")
    }

    @Test
    fun `without a head card the provider entry answers, and without either the answer is null`() {
        val providerEntry = ModelRates(input = 0.08, cacheRead = 0.008, output = 0.28)
        assertEquals(providerEntry, cost.ratesFor(null, "deepseek-flash", providerEntry))
        // A head whose card names a DIFFERENT model does not cover this one — the provider entry does.
        val otherModelOnly = HeadRates { id -> if (id == "deepseek-v4-pro") providerEntry else null }
        assertEquals(providerEntry, cost.ratesFor(otherModelOnly, "deepseek-flash", providerEntry))
        // No card anywhere: null, and the caller falls back to the client's total_cost_usd.
        assertNull(cost.ratesFor(null, "deepseek-flash", null))
        assertNull(cost.ratesFor(otherModelOnly, "deepseek-flash", null))
    }

    // ---- V4-240: the long-context tier, one request at a time -----------------------------------

    private val grok = ModelRates(
        input = 2.0,
        cacheRead = 0.5,
        output = 6.0,
        longContext = LongContextRates(overInputTokens = 199_999, input = 4.0, cacheRead = 1.0, output = 12.0),
    )

    @Test
    fun `a request that reaches xAI's 200k line bills every token at the tier, output included`() {
        // 150000 fresh + 50000 cache read = 200000 input tokens: "reaches 200k".
        val at = TokenBuckets(input = 150_000, cacheRead = 50_000, output = 10_000)
        // (150000 x 4.0 + 50000 x 1.0 + 10000 x 12.0) / 1e6
        assertEquals(0.77, cost.of(at, grok), 1e-12)
        val under = TokenBuckets(input = 149_999, cacheRead = 50_000, output = 10_000)
        // (149999 x 2.0 + 50000 x 0.5 + 10000 x 6.0) / 1e6
        assertEquals(0.384998, cost.of(under, grok), 1e-12)
        // Two requests are judged at their mean: 300000 together is 150000 each, under the line.
        val two = TokenBuckets(input = 300_000)
        assertEquals(0.6, cost.of(two, grok, requests = 2), 1e-12)
        // A threshold nothing reaches keeps every request at the plain card, however many there are.
        val unreachable = grok.copy(longContext = grok.longContext?.copy(overInputTokens = Long.MAX_VALUE))
        assertEquals(0.6, cost.of(two, unreachable, requests = 2), 1e-12)
    }

    @Test
    fun `cache writes count toward the line, and a tier with no write price bills them at its input`() {
        val writes = TokenBuckets(input = 100_000, cacheWrite = 100_000)
        // 200000 input tokens is over 199999: (100000 x 4.0 + 100000 x 4.0) / 1e6
        assertEquals(0.8, cost.of(writes, grok), 1e-12)
    }
}
