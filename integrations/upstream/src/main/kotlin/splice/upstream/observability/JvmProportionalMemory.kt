package splice.upstream.observability

import splice.core.util.HandledFailures
import java.io.IOException
import java.nio.file.Files
import java.nio.file.Path

/** Linux rollup only: PSS is shared proportionally, never exclusive ownership or allocation. */
internal object JvmProportionalMemory {
    fun bytes(): Long? {
        val path = Path.of("/proc/self/smaps_rollup")
        if (!Files.exists(path)) return null
        return try {
            Files.newBufferedReader(path).use { reader ->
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
}

// Read at most sixty-four procfs rollup lines while locating Pss so the sampler's textual scan remains bounded.
private const val MAX_ROLLUP_LINES = 64

// Linux smaps_rollup reports Pss in binary kilobytes, so multiply by 1,024 to expose bytes.
private const val BYTES_PER_KIB = 1_024L
