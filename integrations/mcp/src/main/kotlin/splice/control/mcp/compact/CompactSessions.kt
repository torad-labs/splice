package splice.control.mcp.compact

// why: keeps upstream session cache bounded across long daemon lifetimes.
private const val COMPACT_MAX_UPSTREAM_SESSIONS = 256

// why: Java's own default load factor, which its access-ordered constructor makes the caller spell out.
private const val MAP_LOAD = 0.75f

/** A client's session with one server; two servers may be handed the same id. */
internal data class CompactSessionKey(val server: String, val id: String)

/** The upstream sessions held for clients, by how lately each was used. */
internal class CompactSessions {
    private val held = LinkedHashMap<CompactSessionKey, UpstreamSession>(COMPACT_MAX_UPSTREAM_SESSIONS, MAP_LOAD, true)

    @Synchronized
    operator fun get(key: CompactSessionKey): UpstreamSession? = held[key]

    /** [session] held under [key]; the least recently used one it pushed out, which the caller ends upstream. */
    @Synchronized
    fun add(key: CompactSessionKey, session: UpstreamSession): UpstreamSession? {
        held[key] = session
        return if (held.size > COMPACT_MAX_UPSTREAM_SESSIONS) held.remove(held.keys.first()) else null
    }

    /** [fresh] in place of [stale]; false when [key] no longer holds [stale]. */
    @Synchronized
    fun replace(key: CompactSessionKey, stale: UpstreamSession, fresh: UpstreamSession): Boolean {
        val current = held[key] === stale
        if (current) held[key] = fresh
        return current
    }

    @Synchronized
    fun remove(key: CompactSessionKey): UpstreamSession? = held.remove(key)

    /** [key] let go of when it still holds [dead]. */
    @Synchronized
    fun remove(key: CompactSessionKey, dead: UpstreamSession) {
        if (held[key] === dead) held.remove(key)
    }
}
