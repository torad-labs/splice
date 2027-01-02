// NEW: gateway Responses. The door as a client that speaks OpenAI Responses meets it: Codex, and the ChatGPT app,
// which runs Codex. It asks for the model list in Codex's shape and sends `POST /gateway/v1/responses`.
//
// The door admits it as it admits every caller, by one of the keys the door holds, and refuses in OpenAI's error
// shape, which is the one this client reads a message out of. A key the door does not hold is a 401: Codex answers a
// 401 by asking its key command again, which is the recovery a replaced key needs. (Claude Code's callers get a 400 for
// the same refusal, for a reason that is Claude Code's alone: DOOR_REFUSAL_STATUS.)
//
// The model a request names picks the provider as it does for every caller (DesktopLineup.find: a selector, a readable
// name, or the id the provider runs it as). The request then goes to that provider as it came, for a provider that
// says how its upstream takes one (DoorProvider.responses); a model of any other provider is refused by name, since a
// Responses request is not yet rewritten for another API, nor routed as a provider that moves each conversation
// itself would route it. A name no provider serves is refused by name too: which model should answer for one the door
// does not serve is nobody's to guess. One request is not a guess: the one Codex titles a thread with, under a small
// model it names itself, is answered by the model that thread is using (ThreadTitles).
package splice.desktop

import io.ktor.http.HttpStatusCode
import io.ktor.server.application.ApplicationCall
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import splice.core.topology.desktop.DesktopConfig
import splice.core.util.JsonScalars
import splice.core.util.JsonWire
import splice.core.wire.HttpStatus
import splice.desktop.catalog.CodexModelList
import splice.desktop.catalog.DOOR_MODEL_WAITING
import splice.desktop.catalog.DesktopLineup
import splice.desktop.catalog.DesktopProviders
import splice.desktop.catalog.DoorCatalog
import splice.head.GatewayTurn
import splice.http.JsonReply
import splice.http.RefusalShape
import splice.http.RefusalVoice

internal class ResponsesDoor(private val providers: DesktopProviders, private val desktop: DesktopConfig) {
    private val voice = RefusalVoice(GATEWAY_ERROR_PREFIX, RefusalShape.OPENAI)
    private val body = DoorBody()
    private val codex = CodexModelList()
    private val turns = CodexTurns()
    private val titles = ThreadTitles()

    /** `GET /gateway/v1/models?client_version=…`: the door's models as Codex's list, for [caller], whose key the
     *  request presented (null for a key the door does not hold). */
    suspend fun models(call: ApplicationCall, caller: DoorCaller?) {
        val from = admitted(call, caller) ?: return
        val lineup = providers.lineup()
        val page = codex.page(DoorCatalog(lineup, desktop).door, from.default(lineup))
        JsonReply(HttpStatusCode.OK, JsonWire.string(page)).send(call)
    }

    /** `POST /gateway/v1/responses`: the request sent on to the provider of the model it names, as it came. */
    suspend fun relay(call: ApplicationCall, caller: DoorCaller?) {
        val from = admitted(call, caller) ?: return
        val lineup = providers.lineup()
        val answering = lineup.providers.filter { it.responses != null }
        val request = body.read(call, voice, answering, NO_RESPONSES_PROVIDER) ?: return
        val model = JsonScalars.str(request, REQUEST_MODEL).orEmpty()
        val turn = turns.of(call.request.headers, request)
        val (provider, upstream) = served(lineup, model)
            ?: titled(turn, lineup, from)
            ?: return unserved(call, from, lineup, model)
        val relay = provider.responses
            ?: return voice.refuse(call, HttpStatus.BAD_REQUEST, "model \"$model\" $NOT_OVER_RESPONSES")
        if (!turn.title) titles.turned(turn, model)
        val asked = JsonObject(request + (REQUEST_MODEL to JsonPrimitive(upstream)))
        relay.relay(call, GatewayTurn(JsonWire.bytes(asked), from.named, clientWindow = null))
    }

    /** The provider [model] names and the id it runs the model as: by any name the door resolves for every caller,
     *  or by the id the door's own list gives it, which is how a model of Claude's is named. */
    private fun served(lineup: DesktopLineup, model: String): Pair<DoorProvider, String>? =
        lineup.find(model)?.let { (provider, found) -> provider to found.upstream }
            ?: DoorCatalog(lineup, desktop).door.firstOrNull { it.desktopId == model }
                ?.let { it.provider to it.canonicalId }

    /** The model that answers [turn] when it asks for a thread's title under a name the door serves nobody by: the
     *  one that thread is using, or, for an installation no turn was seen of, the one a new thread of [caller]
     *  starts on. Null for every other request, which is refused by name. */
    private suspend fun titled(
        turn: CodexTurn,
        lineup: DesktopLineup,
        caller: DoorCaller,
    ): Pair<DoorProvider, String>? {
        if (!turn.title) return null
        val thread = titles.modelOf(turn)?.let { served(lineup, it) }
        if (thread != null && thread.first.responses != null) return thread
        val starts = codex.leading(DoorCatalog(lineup, desktop).door, caller.default(lineup))
        return starts?.let { it.provider to it.canonicalId }
    }

    private suspend fun admitted(call: ApplicationCall, caller: DoorCaller?): DoorCaller? {
        if (caller == null) {
            voice.refuse(call, HttpStatus.UNAUTHORIZED, NO_GATEWAY_KEY)
            return null
        }
        val shut = caller.closed() ?: return caller
        voice.refuse(call, HttpStatus.FORBIDDEN, shut)
        return null
    }

    /** Why the door serves no [model], in the words it gives every caller for the same reason. */
    private suspend fun unserved(call: ApplicationCall, caller: DoorCaller, lineup: DesktopLineup, model: String) {
        val off = lineup.offReason(model)
        when {
            off != null -> voice.refuse(call, HttpStatus.BAD_REQUEST, "model not served: $off")
            providers.waiting(lineup, model) != null ->
                voice.refuse(call, HttpStatus.SERVICE_UNAVAILABLE, DOOR_MODEL_WAITING)
            else -> {
                val why = lineup.awayReason(model) ?: "model \"$model\" ${caller.notInDoor}"
                voice.refuse(call, HttpStatus.BAD_REQUEST, why)
            }
        }
    }
}

/** What every refusal the gateway answers a Responses client with starts with. */
private const val GATEWAY_ERROR_PREFIX: String = "splice gateway: "

/** The query Codex asks the model list with, which says the list it reads: its own shape, and no other client's. */
internal const val CODEX_CLIENT_VERSION: String = "client_version"

private const val NO_GATEWAY_KEY =
    "this request's key is not one the Splice gateway holds: it takes the ChatGPT app's key, the terminal's and " +
        "Claude Desktop's; `splice launch chatgpt-desktop` gives the app its own"

private const val NO_RESPONSES_PROVIDER =
    "no signed-in provider takes OpenAI Responses requests; `splice status` lists the providers and their logins"

private const val NOT_OVER_RESPONSES =
    "is served to Claude Code and Claude Desktop only: the gateway does not send its provider OpenAI Responses requests"
