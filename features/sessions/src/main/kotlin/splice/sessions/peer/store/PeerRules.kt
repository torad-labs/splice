// NEW: Oct 27, 2026: what a register may ask for (docs/specs/peer-messaging.md 2.1), moved out of PeerStore.kt unchanged
// when the codex peer joined the store, so the store's file holds the store and this holds the rules it applies.
package splice.sessions.peer.store

import splice.core.topology.PEER_NAME_PATTERN
import splice.storage.io.PathProbe
import java.nio.file.Files

// why: a sendTo entry is a name, a seat name, or a session id (uuid or local_<uuid>); keep quotes and brackets out.
// Dec 21, 2026 (peers on the tailnet): or one of those on another machine, `<target>@<machine>`, the machine one
// lowercase DNS label as its Tailscale name is.
private const val SEND_TO_ENTRY_PATTERN = "^[A-Za-z0-9_-]{1,128}(@[a-z0-9]([a-z0-9-]{0,61}[a-z0-9])?)?$"

internal const val ANY_TARGET = "*"

/** What a register may ask for (2.1): the name, the cwd and the send scope, then whether the name is free.
 *  [configured] is `[daemon] reserved_peer_names`, reserved on top of the built-in names. */
internal class PeerRules(private val configured: Set<String> = emptySet()) {
    private val namePattern = Regex(PEER_NAME_PATTERN)
    private val sendToPattern = Regex(SEND_TO_ENTRY_PATTERN)

    fun wellFormed(name: String): Boolean = namePattern.matches(name)

    /** Why [request] can never succeed, or null. */
    fun malformed(request: PeerRequest): PeerRegistration.Refused? {
        val cwd = PathProbe.spelled(request.cwd)
        val reason = when {
            !namePattern.matches(request.name) -> "a peer name is a lowercase letter, then 1 to 31 of a-z, 0-9 or -"
            cwd?.isAbsolute != true || !Files.isDirectory(cwd) -> "cwd must be an absolute path to a directory"
            !validSendTo(request.sendTo) ->
                "sendTo is [\"*\"] or a list of names and session ids, each here or as <name>@<machine>"
            else -> null
        }
        return reason?.let { PeerRegistration.Refused(PeerRefusal.INVALID, it) }
    }

    /** Why [request]'s name is not free: reserved, registered, or a running session's. */
    fun taken(
        request: PeerRequest,
        liveNames: Set<String>,
        registered: Set<String>,
        folder: PeerFolder,
    ): PeerRegistration.Refused? {
        val name = request.name
        val reason = when {
            name in RESERVED.names || name in configured -> "'$name' is reserved"
            name in registered || Files.exists(folder.dir(name)) -> "a peer named '$name' already exists"
            name in liveNames -> "a running session is named '$name'"
            else -> null
        }
        return reason?.let { PeerRegistration.Refused(PeerRefusal.TAKEN, it) }
    }

    private fun validSendTo(sendTo: List<String>): Boolean =
        sendTo.isNotEmpty() && (sendTo == listOf(ANY_TARGET) || sendTo.all { sendToPattern.matches(it) })

    /** The names no peer may take on any install (2.1): roles a reader could mistake for a person or for Splice itself.
     *  An install's own names are [configured]. */
    private object RESERVED {
        val names: Set<String> = setOf(
            "system", "user", "operator", "human", "assistant", "claude", "anthropic", "splice", "splice-console",
        )
    }
}
