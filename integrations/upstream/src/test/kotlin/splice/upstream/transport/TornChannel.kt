package splice.upstream.transport

import io.ktor.utils.io.ByteReadChannel
import io.ktor.utils.io.InternalAPI
import kotlinx.io.Buffer
import kotlinx.io.Source

// why: a guarded read gives up at MAX_SPURIOUS_WAKEUPS, waiting at most twice for each.
private const val GIVE_UP_AFTER = 4 * MAX_SPURIOUS_WAKEUPS

/**
 * A half-closed peer: never closed, it always claims content is available, yet its read buffer stays empty, so
 * `readAvailable` reads 0 bytes and never suspends. A reader that keeps asking fails its test here, because no
 * coroutine timeout can interrupt a loop that never suspends. Implementing ByteReadChannel is an internal Ktor API,
 * which is fine for a test double.
 */
@OptIn(InternalAPI::class)
internal class TornChannel(private val onAwait: () -> Unit = {}) : ByteReadChannel {
    private var awaits = 0
    override val closedCause: Throwable? = null
    override val isClosedForRead: Boolean = false
    override val readBuffer: Source = Buffer()

    override suspend fun awaitContent(min: Int): Boolean {
        check(++awaits < GIVE_UP_AFTER) { "the reader kept asking a peer that never delivers" }
        onAwait()
        return true
    }

    override fun cancel(cause: Throwable?) { /* test double: nothing to cancel */ }
}
