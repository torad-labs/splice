package splice.control.mcp.hub

import splice.control.mcp.hub.records.HubRecords
import java.nio.file.Path
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.locks.ReentrantLock
import kotlin.concurrent.withLock

/** The action one holder lifecycle operation owns while its socket is locked. */
internal fun interface HubLifecycleAction<T> {
    operator fun invoke(): T
}

/** One socket's lock and how many operations hold it or wait for it; the last one out drops it from the registry. */
private class HubSocketLock {
    val lock = ReentrantLock()
    var users = 0
}

/** Starts and cleanup share one socket lock, so a retired generation cannot unlink its replacement. */
internal class HubHolderLifecycle {
    private val locks = ConcurrentHashMap<String, HubSocketLock>()

    fun <T> serial(socket: String, action: HubLifecycleAction<T>): T {
        val held = checkNotNull(
            locks.compute(socket) { _, current -> (current ?: HubSocketLock()).also { it.users += 1 } },
        )
        return try {
            held.lock.withLock { action() }
        } finally {
            locks.compute(socket) { _, _ ->
                held.users -= 1
                held.takeIf { it.users > 0 }
            }
        }
    }

    /** Replacement actions lock every socket in lexical order, so reciprocal old/candidate work cannot deadlock. */
    fun <T> serial(sockets: Set<String>, action: HubLifecycleAction<T>): T =
        serial(sockets.toSortedSet().toList(), 0, action)

    private fun <T> serial(sockets: List<String>, index: Int, action: HubLifecycleAction<T>): T =
        if (index == sockets.size) {
            action()
        } else {
            serial(sockets[index]) { serial(sockets, index + 1, action) }
        }
}

/** One shared record owner carries every reusable-record update through the same socket lifecycle lock. */
internal class HubHolderContext(dir: Path) {
    val records = HubRecords(dir)
    val scope = HubHolderScope()
    val lifecycle = HubHolderLifecycle()
    val liveness = HubHolderLiveness(records, scope, lifecycle)
}
