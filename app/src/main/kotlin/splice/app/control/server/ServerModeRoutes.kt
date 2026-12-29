// NEW: server mode (docs/specs/server-mode.md, F1, F3, F4 and F12). The control plane's routes on a server's keys, people,
// teams and upstreams, behind the management key on loopback, which is how `splice server` reaches the daemon that holds
// them. A daemon with no server mode answers each 409, saying why it has none (ServerModeReplies). The ledger's routes
// are ServerLedgerRoutes, and ServerMount registers both.
package splice.app.control.server

import io.ktor.server.application.ApplicationCall
import io.ktor.server.routing.Route
import io.ktor.server.routing.delete
import io.ktor.server.routing.get
import io.ktor.server.routing.post
import io.ktor.server.routing.put
import splice.app.control.mount.ControlGuard
import splice.http.JsonBody
import splice.server.audit.DEFAULT_AUDIT_TAIL

internal class ServerModeRoutes(private val replies: ServerModeReplies, private val guard: ControlGuard) {
    private val jsonBody = JsonBody()

    fun register(route: Route) {
        route.get("/api/server/keys") { guard.guarded(call) { listKeys(call) } }
        route.post("/api/server/keys") { guard.guarded(call) { createKey(call) } }
        route.post("/api/server/keys/import") { guard.guarded(call) { importKey(call) } }
        route.delete("/api/server/keys/{$PREFIX_PARAM}") { guard.guarded(call) { revokeKey(call) } }
        route.delete("/api/server/people/{$PERSON_PARAM}/keys") { guard.guarded(call) { revokePerson(call) } }
        route.put("/api/server/people/{$PERSON_PARAM}") { guard.guarded(call) { setPerson(call) } }
        route.put("/api/server/teams/{$TEAM_PARAM}") { guard.guarded(call) { setTeam(call) } }
        route.get("/api/server/upstreams") { guard.guarded(call) { listUpstreams(call) } }
        route.get("/api/server/audit") { guard.guarded(call) { listAudit(call) } }
        route.post("/api/server/backup") { guard.guarded(call) { runBackup(call) } }
    }

    private suspend fun listKeys(call: ApplicationCall) {
        val mode = replies.running(call) ?: return
        replies.say(call, mode.keyApi.list(call.request.queryParameters[PERSON_PARAM]))
    }

    /** Mints one key from {"person", "name"?, "expires"?}. The key itself is answered this once. */
    private suspend fun createKey(call: ApplicationCall) {
        val mode = replies.running(call) ?: return
        replies.say(call, mode.keyApi.create(jsonBody.parse(call)))
    }

    private suspend fun importKey(call: ApplicationCall) {
        val mode = replies.running(call) ?: return
        replies.say(call, mode.keyApi.importKey(jsonBody.parse(call)))
    }

    private suspend fun revokeKey(call: ApplicationCall) {
        val mode = replies.running(call) ?: return
        replies.say(call, mode.keyApi.revoke(call.parameters[PREFIX_PARAM].orEmpty()))
    }

    /** Offboarding: revokes every key of one person. */
    private suspend fun revokePerson(call: ApplicationCall) {
        val mode = replies.running(call) ?: return
        replies.say(call, mode.keyApi.revokePerson(call.parameters[PERSON_PARAM].orEmpty()))
    }

    /** One person's own settings: {"inflight"?, "rpm"?, "upstream"?, "team"?, "commands"?}. */
    private suspend fun setPerson(call: ApplicationCall) {
        val mode = replies.running(call) ?: return
        replies.say(call, mode.personApi.set(call.parameters[PERSON_PARAM].orEmpty(), jsonBody.parse(call)))
    }

    /** One team's settings: {"commands"} (F12). */
    private suspend fun setTeam(call: ApplicationCall) {
        val mode = replies.running(call) ?: return
        replies.say(call, mode.teamApi.set(call.parameters[TEAM_PARAM].orEmpty(), jsonBody.parse(call)))
    }

    private suspend fun listUpstreams(call: ApplicationCall) {
        val mode = replies.running(call) ?: return
        replies.say(call, mode.upstreamApi.list())
    }

    private suspend fun listAudit(call: ApplicationCall) {
        val mode = replies.running(call) ?: return
        val tail = call.request.queryParameters["tail"]?.toIntOrNull() ?: DEFAULT_AUDIT_TAIL
        replies.say(call, mode.audit.list(tail))
    }

    private suspend fun runBackup(call: ApplicationCall) {
        val mode = replies.running(call) ?: return
        replies.say(call, mode.backup.now())
    }
}

private const val PREFIX_PARAM = "prefix"
private const val PERSON_PARAM = "person"
private const val TEAM_PARAM = "team"
