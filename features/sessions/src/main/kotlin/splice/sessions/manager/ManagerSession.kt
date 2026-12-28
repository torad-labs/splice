// NEW: Oct 15, 2026 (the splice manager) — the one resident Claude Code session the console's composer is the door to.
// A new gateway manager takes {"head":"door","model":"<selector>"}. Sending just the head again keeps that model.
//
//   GET  /api/manager          the state (ManagerReplies), read only: nothing is created or written
//   POST /api/manager/start    make the folder ready, then find, adopt, resume or start it (ManagerStart)
//                              200 the state once it registered; 202 the state while it asks something first;
//                              409 on a refused start; 503 no terminal
//
// Where the manager is, is read afresh on every call (ManagerLookup): the pointer splice keeps (ManagerPointer), the
// session registry, the panes splice opened, and the transcripts in the folder.
package splice.sessions.manager

import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.serialization.json.Json
import splice.core.session.SessionLines
import splice.core.util.Cancellables
import splice.core.util.JsonScalars
import splice.core.util.SafeFailureText
import splice.http.JsonReply
import splice.sessions.http.Refusal

public class ManagerSession(
    private val home: ManagerFolder,
    private val pointers: ManagerPointerStore,
    heads: ManagerHeads,
    ports: ManagerDrive,
    /** What each session's status line last said; the state carries the manager's. */
    lines: SessionLines = SessionLines(),
) {
    private val lookup = ManagerLookup(ports)
    private val replies = ManagerReplies(lookup, pointers, heads, lines)
    private val starts = ManagerStart(ports, pointers, lookup, replies)

    /** One start at a time: a second press while the first waits for its session finds that session when it
     *  gets its turn, so two clicks never open two managers. */
    private val one = Mutex()

    public fun state(): JsonReply = replies.state(home.folder())

    public suspend fun startJson(body: String): JsonReply = one.withLock {
        Cancellables.runCatchingCancellable { home.ensure() }.fold(
            onSuccess = { folder ->
                val request = JsonScalars.objectOrNull(Json, body)
                val head = JsonScalars.str(request, "head")?.takeIf(String::isNotBlank)
                val model = request?.get("model")?.let(JsonScalars::strIfString)
                starts.start(folder, head, model)
            },
            onFailure = {
                replies.refuse(
                    "the manager's folder could not be made ready: " + SafeFailureText.render(it),
                    Refusal.FOLDER_MISSING,
                )
            },
        )
    }
}
