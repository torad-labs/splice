package splice.codemode

import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.yield

/** Waits for the pool to clear a generation, not merely for its underlying process to exit. */
internal object HostLifecycleAwait {
    suspend fun ended(messages: Collection<String>) = withTimeout(5_000) {
        while (messages.none { it.contains("placement cleared") }) yield()
    }
}
