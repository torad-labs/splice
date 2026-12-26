package splice.codemode.bridge.clientscripts

/** The client's scripts still running with nobody reading them, oldest first: the next `wait` on one takes it. The
 *  registry keeps them beside the parked path's cells, since both paths start in one pool and either may need a slot
 *  the other holds. */
internal class ClientScriptCells {
    private val unread = LinkedHashMap<Pair<String, String>, ClientScriptCell>()

    fun hold(owner: String, cell: ClientScriptCell) {
        val id = cell.engine?.cellId ?: return
        synchronized(unread) { unread[owner to id] = cell }
    }

    fun take(owner: String, id: String): ClientScriptCell? = synchronized(unread) { unread.remove(owner to id) }

    fun of(owner: String): List<ClientScriptCell> =
        synchronized(unread) { unread.filterKeys { it.first == owner }.values.toList() }

    fun closeOldest(): Boolean {
        val oldest = synchronized(unread) { unread.keys.firstOrNull()?.let { unread.remove(it) } } ?: return false
        oldest.engine?.close()
        return true
    }

    fun closeSession(owner: String) {
        val ended = synchronized(unread) { of(owner).also { unread.values.removeAll(it.toSet()) } }
        ended.forEach { it.engine?.close() }
    }

    fun clear(): Unit = synchronized(unread) { unread.clear() }
}
