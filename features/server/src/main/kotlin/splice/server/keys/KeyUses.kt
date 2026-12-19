package splice.server.keys

import splice.server.profile.SIGNIN_SOURCE
import splice.server.profile.ServerKey
import java.time.Clock
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicLong

/** Hot-path usage timestamps, folded into the next committed key file without taking the mutation lock per request. */
internal class KeyUses(clock: Clock) {
    private val used = ConcurrentHashMap<String, Long>()
    private val version = AtomicLong(0L)

    @Volatile
    private var persisted = 0L

    @Volatile
    private var keptAt = clock.millis()

    fun rotationPending(key: ServerKey): Boolean = key.source == SIGNIN_SOURCE && key.device != null && first(key)

    fun first(key: ServerKey): Boolean = key.lastUsedAt == null && !used.containsKey(key.prefix)

    fun record(key: ServerKey, now: Long) {
        var advanced = false
        used.compute(key.prefix) { _, prev ->
            val kept = key.lastUsedAt
            val current = when {
                prev == null -> kept
                kept == null -> prev
                else -> maxOf(prev, kept)
            }
            if (current == null || now > current) {
                advanced = true
                now
            } else {
                prev
            }
        }
        if (advanced) version.incrementAndGet()
    }

    fun merged(key: ServerKey): ServerKey {
        val latest = used[key.prefix] ?: return key
        val monotonic = key.lastUsedAt?.let { maxOf(it, latest) } ?: latest
        return if (monotonic == key.lastUsedAt) key else key.used(monotonic)
    }

    fun observed(): Long = version.get()

    fun pending(now: Long, age: Long): Boolean = observed() != persisted && now - keptAt >= age

    fun committed(writtenVersion: Long, now: Long) {
        persisted = writtenVersion
        keptAt = now
    }
}
