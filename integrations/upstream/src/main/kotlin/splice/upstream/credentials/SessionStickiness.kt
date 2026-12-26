// NEW: split from AccountPool — per-session sticky account choices, LRU-bounded.
package splice.upstream.credentials

import splice.core.util.LruSizing

internal class SessionStickiness(private val limit: Int = MAX_TRACKED_SESSIONS) {
    // Access order keeps active sessions sticky without retaining every session the daemon ever saw.
    private val sessions = LinkedHashMap<String, SessionAccount>(
        LruSizing.INITIAL_CAPACITY,
        LruSizing.LOAD_FACTOR,
        true,
    )

    fun load(sessionId: String?): SessionAccount? = synchronized(sessions) { sessionId?.let(sessions::get) }

    fun <T> withLock(block: SessionEdit<T>): T =
        synchronized(sessions) { block(sessions).also { trim(sessions) } }

    fun snapshot(sessionIds: Collection<String>): Map<String, SessionAccount?> =
        synchronized(sessions) { sessionIds.associateWith(sessions::get) }

    fun clear() {
        synchronized(sessions) { sessions.clear() }
    }

    private fun trim(sessions: MutableMap<String, SessionAccount>) {
        while (sessions.size > limit) sessions.remove(sessions.keys.first())
    }
}

internal fun interface SessionEdit<T> {
    operator fun invoke(sessions: MutableMap<String, SessionAccount>): T
}

// why: bounds per-head session stickiness so inactive sessions cannot retain every session the daemon ever saw.
private const val MAX_TRACKED_SESSIONS = 4_096
