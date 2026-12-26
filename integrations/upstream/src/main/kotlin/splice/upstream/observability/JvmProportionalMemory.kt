package splice.upstream.observability

import splice.core.util.ElapsedClock
import splice.core.util.HandledFailures
import splice.core.util.MonoClock
import java.io.IOException
import java.nio.file.Files
import java.nio.file.Path

/**
 * Linux rollup only: PSS is shared proportionally, never exclusive ownership or allocation. A reading is kept for
 * [PSS_KEPT_MS], because the kernel walks every page this process maps to answer one.
 */
internal class JvmProportionalMemory(
    private val rollup: Path = Path.of("/proc/self/smaps_rollup"),
    private val elapsed: ElapsedClock = ElapsedClock(MonoClock::nowMs),
) {
    private var kept: Reading? = null

    @Synchronized
    fun bytes(): Long? {
        val now = elapsed()
        val reading = kept?.takeIf { now - it.atMs < PSS_KEPT_MS } ?: Reading(now, read()).also { kept = it }
        return reading.bytes
    }

    private fun read(): Long? {
        if (!Files.exists(rollup)) return null
        return try {
            Files.newBufferedReader(rollup).use { reader ->
                reader.lineSequence().take(MAX_ROLLUP_LINES).firstOrNull { it.startsWith("Pss:") }
                    ?.removePrefix("Pss:")?.trim()?.substringBefore(' ')?.toLongOrNull()?.times(BYTES_PER_KIB)
            }
        } catch (failure: IOException) {
            HandledFailures.record("upstream.jvm_pss.read_smaps_rollup", failure)
            null
        } catch (failure: SecurityException) {
            HandledFailures.record("upstream.jvm_pss.read_smaps_rollup", failure)
            null
        }
    }

    private data class Reading(val atMs: Long, val bytes: Long?)
}

// Keep a reading for a minute: at 1.6 GB resident, one costs 25 ms of kernel CPU, and the sampler asks every 5 s.
private const val PSS_KEPT_MS = 60_000L

// Read at most sixty-four procfs rollup lines while locating Pss so the sampler's textual scan remains bounded.
private const val MAX_ROLLUP_LINES = 64

// Linux smaps_rollup reports Pss in binary kilobytes, so multiply by 1,024 to expose bytes.
private const val BYTES_PER_KIB = 1_024L
