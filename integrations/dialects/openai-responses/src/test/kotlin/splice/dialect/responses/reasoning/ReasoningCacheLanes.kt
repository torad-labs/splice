package splice.dialect.responses.reasoning

import org.junit.jupiter.api.Assertions.assertTrue
import java.nio.file.Path

/** The caches one test opens over [state], one after another, as a restarting head does. A cache writes its records
 *  behind its puts, on its write lane, so opening the next one first lands every earlier lane's records (the drain the
 *  head's stop runs). A test lands them once more when it ends, before its folder goes. */
internal class ReasoningCacheLanes(private val state: Path) {
    private val lanes = mutableListOf<ReasoningCacheWrites>()

    fun land() = lanes.forEach { assertTrue(it.drain(LAND_MS), "a cache's records did not land") }

    fun open(maxTotalBytes: Long = REASONING_BOUND_BYTES): ReasoningCache {
        land()
        return ReasoningCache(
            maxTotalBytes = maxTotalBytes,
            writes = ReasoningCacheWrites(ReasoningCacheFiles(state) {}).also(lanes::add),
        )
    }
}

// How long to wait for a cache's records to land: far above what landing takes on a disk nobody holds.
private const val LAND_MS = 10_000L
