// NEW: place-addressed native login, with polling through the existing head login route.
package splice.accounts.claude

import io.ktor.http.HttpStatusCode
import io.ktor.server.application.ApplicationCall
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonPrimitive
import splice.accounts.AccountReplies
import splice.accounts.signin.LoginStatusJson
import splice.core.util.JsonScalars
import splice.http.JsonBody

private const val CODE_SHAPE = "native login code body must be {\"code\": \"...\"}"

private data class NativeLoginRequest(val label: String?)

/** The key a name in a route reaches, the control plane's own resolution: a sign-in is kept under the key of what it
 *  signs in to, and a page may name that by another name (`claude` for the provider that forwards Claude Code's login,
 *  control-acts-by-provider), so a sign-in is matched to the key its name reaches, never to the name as typed. */
public fun interface ClaudeLoginKeys {
    public fun keyOf(name: String): String
}

public class ClaudeLoginRoutes(
    private val source: ClaudeLoginPlacesSource,
    private val keys: ClaudeLoginKeys = ClaudeLoginKeys { it },
) {
    private val body = JsonBody()

    public suspend fun login(call: ApplicationCall) {
        val owner = owner(call) ?: return
        val place = place(call, owner) ?: return
        val request = request(call) ?: return
        AccountReplies.respond(call, LoginStatusJson.json(owner.login(place, request.label)))
    }

    private suspend fun request(call: ApplicationCall): NativeLoginRequest? {
        val parsed = body.parse(call)
        if (parsed == null) {
            AccountReplies.respondError(call, "native login body must be a JSON object", HttpStatusCode.BadRequest)
            return null
        }
        val label = parsed["label"]
        if (label != null && label != JsonNull) {
            if (label !is JsonPrimitive || !label.isString) {
                AccountReplies.respondError(call, "native login label must be a string", HttpStatusCode.BadRequest)
                return null
            }
        }
        return NativeLoginRequest((label as? JsonPrimitive)?.takeIf { it.isString }?.content)
    }

    /** False leaves an OAuth id to the existing route; a native id is answered only on its own head. */
    public suspend fun poll(call: ApplicationCall): Boolean {
        val status = source()?.poll(call.parameters["id"].orEmpty()) ?: return false
        if (keys.keyOf(call.parameters["head"].orEmpty()) != status.head) return false
        AccountReplies.respond(call, LoginStatusJson.json(status))
        return true
    }

    /** A body that is not {"code": "..."} is the caller's mistake, a 400 as the login start answers; only a code the
     *  sign-in will not take now is a conflict. */
    public suspend fun submit(call: ApplicationCall) {
        val owner = owner(call) ?: return
        val id = call.parameters["id"].orEmpty()
        val status = owner.poll(id)
        val code = JsonScalars.str(body.parse(call), "code")
        when {
            status == null || status.head != keys.keyOf(call.parameters["head"].orEmpty()) ->
                AccountReplies.respondError(call, "unknown native login id", HttpStatusCode.NotFound)
            code == null ->
                AccountReplies.respondError(call, CODE_SHAPE, HttpStatusCode.BadRequest)
            !owner.submit(id, code) ->
                AccountReplies.respondError(call, "native login is not accepting that code", HttpStatusCode.Conflict)
            else -> AccountReplies.respond(call, LoginStatusJson.json(owner.poll(id) ?: status))
        }
    }

    private suspend fun owner(call: ApplicationCall): ClaudeLoginPlaces? {
        val owner = source()
        if (owner == null) {
            AccountReplies.respondError(call, "native Claude logins are not wired", HttpStatusCode.ServiceUnavailable)
        }
        return owner
    }

    private suspend fun place(call: ApplicationCall, owner: ClaudeLoginPlaces): ClaudeLoginPlaceId? {
        val place = ClaudeLoginPlaceId.entries.firstOrNull { it.wire == call.parameters["place"] }
        if (place == null || owner.places().none { it.id == place }) {
            AccountReplies.respondError(call, "unknown native Claude login place", HttpStatusCode.NotFound)
            return null
        }
        return place
    }
}
