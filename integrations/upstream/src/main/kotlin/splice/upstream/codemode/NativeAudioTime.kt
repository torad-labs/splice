// PORT-OF: codex-rs/utils/audio/src/lib.rs normalized_samples and tokens_for_samples @ rust-v0.179.0.
package splice.upstream.codemode

import java.math.BigInteger

/** A recording's length in its container's own unit: [ticks] of [numerator]/[denominator] seconds each. */
internal data class NativeAudioTime(val ticks: Long, val denominator: Long, val numerator: Long = 1) {
    /** Rounds up once to 24 kHz samples, so an exact length never gains one, then up to tokens. */
    fun tokens(): Long {
        val scaled = BigInteger.valueOf(ticks) * BigInteger.valueOf(numerator) * BigInteger.valueOf(SAMPLE_RATE)
        val samples = ceiling(scaled, BigInteger.valueOf(denominator)).min(BigInteger.valueOf(Long.MAX_VALUE))
        return ceiling(samples, BigInteger.valueOf(SAMPLES_PER_TOKEN)).toLong()
    }

    private fun ceiling(value: BigInteger, by: BigInteger): BigInteger = (value + by - BigInteger.ONE) / by
}

// why: Responses hydrates each recording as 24 kHz mono (codex-utils-audio RESPONSES_SAMPLE_RATE).
private const val SAMPLE_RATE: Long = 24_000

// why: codex-utils-audio charges AUDIO_TOKENS_PER_SECOND = 10, which is one token for each 2,400 such samples.
private const val SAMPLES_PER_TOKEN: Long = SAMPLE_RATE / 10
