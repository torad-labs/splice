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

    /** What each of [sessionIds] is on, null for one with no choice. Read by walking the entries, which moves none: a
     *  `get` would make every listed session the newest, and the next turn would evict one that is running instead. */
    fun snapshot(sessionIds: Collection<String>): Map<String, SessionAccount?> {
        val listed = LinkedHashMap<String, SessionAccount?>()
        sessionIds.forEach { listed[it] = null }
        synchronized(sessions) {
            sessions.forEach { (id, session) -> if (id in listed) listed[id] = session }
        }
        return listed
    }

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
