package splice.head.perf

import splice.core.util.Cancellables
import splice.storage.io.AsyncFileIo
import java.io.IOException
import java.nio.file.Path
import java.util.concurrent.Callable
import java.util.concurrent.CountDownLatch
import java.util.concurrent.atomic.AtomicReference

/** Runs one operation on the file lane that makes every other write under [stateDir], and waits for it. */
internal class TurnFileLane(private val stateDir: Path) {
    /** What [operation] answered, or its failure. [refused] is the failure's text when the lane takes no more work. */
    fun <T> await(refused: String, operation: Callable<T>): T {
        val ready = CountDownLatch(1)
        val result = AtomicReference<Result<T>?>(null)
        val queued = AsyncFileIo.submit(owner = stateDir) {
            try {
                result.set(Cancellables.runCatchingCancellable { operation.call() })
            } finally {
                ready.countDown()
            }
        }
        if (!queued) throw IOException(refused)
        // The control route bounds each HTTP wait. The original operation follows the lane to completion.
        ready.await()
        return checkNotNull(result.get()).getOrThrow()
    }
}
