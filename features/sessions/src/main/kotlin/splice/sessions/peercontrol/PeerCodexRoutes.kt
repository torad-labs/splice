// NEW: Oct 27, 2026 (docs/peers.md, "A Codex thread as a peer"): POST /api/peers/codex, behind the management key, the
// route `splice peer codex attach` calls. It registers a native Codex thread as the peer `codex-<thread id>`, or brings
// the one there up to date, then starts its helper and answers once the helper's record is on the registry, as a
// register does. A Codex home with no app-server listening, or whose app-server has not loaded the thread, is refused:
// no message could reach the thread.
package splice.sessions.peercontrol

import io.ktor.http.HttpStatusCode
import io.ktor.server.application.ApplicationCall
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import splice.core.util.JsonScalars
import splice.core.util.LogSafe
import splice.http.JsonBody
import splice.sessions.peer.codex.CodexBinding
import splice.sessions.peer.codex.CodexNames
import splice.sessions.peer.codex.CodexRequest
import splice.sessions.peer.codex.NativeProcess
import splice.sessions.peer.store.CodexAttach
import splice.sessions.peer.store.CodexPeers
import splice.sessions.peer.store.PeerRefusal
import splice.sessions.peerhost.codex.CodexAppServers
import splice.upstream.codemode.ProcessDispatchers

private const val ATTACH_SHAPE =
    "body must be {\"thread\", \"home\", \"cwd\"}, with optional \"peerName\" and " +
        "\"owner\": {\"pid\", \"procStart\", \"pidDomain\"}"

public class PeerCodexRoutes(private val parts: PeerParts) {
    private val jsonBody = JsonBody()
    private val names = CodexNames()
    private val rules = CodexPeers()
    private val servers = CodexAppServers(ProcessDispatchers().io())

    /** POST /api/peers/codex. */
    public suspend fun attach(call: ApplicationCall) {
        attached(jsonBody.parse(call)).send(call)
    }

    private suspend fun attached(body: JsonObject?): PeerAnswer {
        val request = request(body) ?: return PeerReplies.refuse(HttpStatusCode.BadRequest, ATTACH_SHAPE)
        rules.malformed(request)?.let { why -> return PeerReplies.refuse(HttpStatusCode.BadRequest, why) }
        // The home's app-server must hold the thread now: one that listens nowhere, or that has not loaded it, could
        // never pass the thread a message, and its helper would end at once (Oct 30, 2026).
        servers.unreachable(request.binding)?.let { why ->
            return PeerReplies.refuse(HttpStatusCode.Conflict, "$why, so no message could reach the thread")
        }
        return when (val outcome = parts.store.attachCodex(request)) {
            is CodexAttach.Refused -> PeerReplies.refuse(
                if (outcome.why == PeerRefusal.INVALID) HttpStatusCode.BadRequest else HttpStatusCode.Conflict,
                outcome.reason,
            )
            is CodexAttach.Attached -> started(outcome, request)
        }
    }

    /** A changed peer's helper starts anew, so its record says what peer.json now says; an unchanged one starts only
     *  when none runs. */
    private suspend fun started(outcome: CodexAttach.Attached, request: CodexRequest): PeerAnswer {
        val name = outcome.config.name
        val helpers = parts.helpers
        if (outcome.fresh) {
            helpers?.stop(name)
            parts.log("[peers] attached ${LogSafe.str(name)}\n")
        }
        val pid = helpers?.start(name)
        return PeerReplies.ok(
            if (outcome.fresh) HttpStatusCode.Created else HttpStatusCode.OK,
            buildJsonObject {
                put("name", name)
                put("sessionId", outcome.config.sessionId)
                put("keyFile", outcome.keyFile.toString())
                put("socket", helpers?.running(name)?.socket)
                put("pid", pid)
                put("owner", request.binding.owner?.pid)
            },
        )
    }

    /** The request in [body], or null when a field is missing or an owner is given but not whole. */
    private fun request(body: JsonObject?): CodexRequest? {
        val process = (body?.get("owner") as? JsonObject)?.let(::process)
        val ownerWhole = body?.containsKey("owner") != true || process != null
        val thread = PeerReplies.string(body, "thread")?.let(names::thread)
        val home = PeerReplies.string(body, "home")
        val peerName = PeerReplies.string(body, "peerName")
        if (body?.containsKey("peerName") == true && peerName == null) return null
        val binding = thread?.let { id -> home?.let { CodexBinding(id, it, process) } }?.takeIf { ownerWhole }
        return binding?.let { whole -> PeerReplies.string(body, "cwd")?.let { CodexRequest(whole, it, peerName) } }
    }

    private fun process(owner: JsonObject): NativeProcess? {
        val pid = JsonScalars.long(owner, "pid")?.takeIf { it > 0L }
        val start = JsonScalars.str(owner, "procStart")?.takeIf { it.isNotBlank() }
        val domain = JsonScalars.str(owner, "pidDomain")?.takeIf { it.isNotBlank() }
        return pid?.let { id -> start?.let { begun -> domain?.let { NativeProcess(id, begun, it) } } }
    }
}
