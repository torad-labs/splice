// NEW: Oct 13, 2026 — which sessions hold each MCP server (spec §8: "ownership visible per session"). A copy Claude
// Code started belongs to the Claude Code process it runs under; a copy the hub serves belongs to every session the
// hub's front has bound to that server's holder. Both are a Claude Code pid, and the session registry names the
// session that pid runs, so a server reads the same sessions whoever runs it.
package splice.mcp.sources

/** The hub's sessions per server: Claude Code's name for the server, and the launch ids (the Claude Code pids) of
 *  the sessions its front has bound to that server's holders. Empty where the hub is off or saved nothing readable. */
public fun interface McpAttached {
    public fun sessions(): Map<String, Set<String>>
}

/** One session as the console names it: its id, the door to it on Sessions, and its name, null when it has none. */
public data class McpSessionRef(public val id: String, public val name: String?)

/** Every live session the registry knows, by the pid of its Claude Code process, read once per measurement. */
public fun interface McpSessionsByPid {
    public fun all(): Map<Long, McpSessionRef>
}

/** Where the two halves are read: the hub's bindings and the registry's sessions. */
public data class McpHolders(public val attached: McpAttached, public val sessions: McpSessionsByPid)

/** The processes a process started. */
internal fun interface McpChildren {
    fun of(pid: Long): List<Long>
}

/** One measurement's view: the hub's bindings and the registry's sessions, each read once. */
internal class McpHeldBy(attached: McpAttached, sessions: McpSessionsByPid, private val children: McpChildren) {
    private val hub = attached.sessions()
    private val byPid = sessions.all()

    /** The sessions holding [server]: the owners of the copies Claude Code started, and the hub's bound launches. A
     *  pid the registry does not know (a session that ended, or one it cannot read) is left out, never named by id. */
    public fun of(server: String, owners: Collection<Long>): List<McpSessionRef> {
        val launches = hub[server].orEmpty().mapNotNull(String::toLongOrNull)
        return (owners + launches).distinct().flatMap(::named).distinctBy { it.id }
    }

    /** The session [pid] runs, or for a launch of Claude Desktop's the one under it: seatd's pipe takes the launcher's
     *  process and starts Claude Code as its child. */
    private fun named(pid: Long): List<McpSessionRef> =
        byPid[pid]?.let(::listOf) ?: children.of(pid).mapNotNull(byPid::get)
}
