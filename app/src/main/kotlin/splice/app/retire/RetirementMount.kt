// NEW: head-catalog (gw-retire, gw-check). The routes `splice claude retire`, `restore` and `check` ask, behind the
// management key:
//
//   POST /api/claude/retire    {"heads": [<command|key>...]} or {"all": true}, one of them: HeadRetirement
//   POST /api/claude/restore   the same shape: bring them back from their backups
//                              Either takes "anyway": true to go ahead where the answer without it said why not.
//   GET  /api/claude/heads     how each head's command launches now, read without launching anything
//
// Retire and restore always answer 200 with {"ok", "said": [...]}: a head refused is part of the answer, said beside
// the ones that did retire, and `ok` false sets the command's exit status.
package splice.app.retire

import io.ktor.http.HttpStatusCode
import io.ktor.server.application.ApplicationCall
import io.ktor.server.routing.Route
import io.ktor.server.routing.get
import io.ktor.server.routing.post
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.add
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonArray
import splice.app.control.mount.ControlGuard
import splice.http.JsonBody
import splice.http.JsonReply

internal class RetirementMount(private val retirement: HeadRetirement, private val guard: ControlGuard) {
    private val jsonBody = JsonBody()
    private val unclear = buildJsonObject {
        put("ok", false)
        putJsonArray("said") {
            add("name the old commands as \"heads\": [\"<command>\"], or send \"all\": true alone for every one")
        }
    }

    fun register(route: Route) {
        route.post("/api/claude/retire") {
            guard.guarded(call) { asked(call, retirement::retire) }
        }
        route.post("/api/claude/restore") {
            guard.guarded(call) { asked(call, retirement::restore) }
        }
        route.get("/api/claude/heads") {
            guard.guarded(call) { JsonReply(HttpStatusCode.OK, retirement.launchFacts().toString()).send(call) }
        }
    }

    /** [act] on the heads the body names, or on all of them, answered whole. A body that says neither, or both, is
     *  told what to send, and nothing is acted on. */
    private suspend fun asked(call: ApplicationCall, act: RetirementAct) {
        val body = jsonBody.parse(call) ?: JsonObject(emptyMap())
        val names = named(body["heads"])
        val anyway = body["anyway"] == JsonPrimitive(true)
        val answer = when {
            names != null && "all" !in body -> act(RetirementAsk(names, all = false, anyway))
            "heads" !in body && body["all"] == JsonPrimitive(true) ->
                act(RetirementAsk(emptyList(), all = true, anyway))
            else -> unclear
        }
        JsonReply(HttpStatusCode.OK, answer.toString()).send(call)
    }

    /** The names in [heads], or null unless it is a list of one or more strings and nothing else. */
    private fun named(heads: JsonElement?): List<String>? = (heads as? JsonArray)
        ?.map { (it as? JsonPrimitive)?.takeIf(JsonPrimitive::isString)?.content ?: return null }
        ?.takeIf { it.isNotEmpty() }
}

/** The heads [names] name, or every one with [all]; [anyway] once the person was told what stands in the way and chose
 *  to go ahead. */
internal data class RetirementAsk(val names: List<String>, val all: Boolean, val anyway: Boolean)

/** Retiring or restoring what an ask names. */
internal fun interface RetirementAct {
    suspend operator fun invoke(ask: RetirementAsk): JsonObject
}
