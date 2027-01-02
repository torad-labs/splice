// NEW: any-harness. The gateway as a client that speaks OpenAI Chat Completions meets it: OpenCode, Pi, and anything
// built on an OpenAI SDK. It sends `POST /gateway/v1/chat/completions`.
//
// This route is a translation, not a relay. The request is read as the Messages request it asks for (CompletionRequest)
// and then takes the way every turn of the gateway takes (DoorTurns: the model it names picks the provider, whatever
// API that provider speaks, and the turn runs with its admission, logins, holds and everything Splice does around a
// turn). The answer is said back in Chat Completions as it is written (ChatReplyCall). So a model the gateway serves
// to Claude Code is served here too, and a tool Splice answers inside a turn is answered for this client as well.
//
// The gateway admits it by one of its keys and refuses in OpenAI's shape (GatewayKeys).
package splice.desktop

import io.ktor.server.application.ApplicationCall
import kotlinx.serialization.json.JsonObject
import splice.core.util.WallClock
import splice.core.wire.HttpStatus
import splice.desktop.catalog.DesktopProviders
import splice.desktop.chat.ChatAsked
import splice.desktop.chat.ChatReplyCall
import splice.desktop.chat.CompletionRequest
import java.util.concurrent.TimeUnit

/** The way a turn of the gateway takes once its request is read: routed by the model it names and served. */
internal fun interface DoorTurns {
    /** [request], a Messages request from [caller], answered into [call]. */
    suspend fun run(call: ApplicationCall, caller: DoorCaller, request: JsonObject)
}

internal class ChatCompletionsDoor(
    private val providers: DesktopProviders,
    private val clock: WallClock,
    private val turns: DoorTurns,
) {
    private val keys = GatewayKeys()
    private val body = DoorBody()
    private val requests = CompletionRequest()

    /** `POST /gateway/v1/chat/completions`, for [caller], whose key the request presented (null for a key the
     *  gateway does not hold). */
    suspend fun answer(call: ApplicationCall, caller: DoorCaller?) {
        val from = keys.admitted(call, caller) ?: return
        // A key that opens the Responses route alone (the ChatGPT app's) is told so, as the routes Claude Code speaks
        // tell it: a chat completion is a turn through the same pipeline as theirs.
        val narrow = from.notOverMessages
        if (narrow != null) return keys.voice.refuse(call, HttpStatus.FORBIDDEN, narrow)
        val request = body.read(call, keys.voice, providers.lineup().providers, NO_CHAT_PROVIDER) ?: return
        when (val asked = requests.read(request, call.request.headers)) {
            is ChatAsked.Refused -> keys.voice.refuse(call, HttpStatus.BAD_REQUEST, asked.why)
            is ChatAsked.Turn -> {
                val created = TimeUnit.MILLISECONDS.toSeconds(clock())
                turns.run(ChatReplyCall(call, asked, created), from, asked.body)
            }
        }
    }
}

private const val NO_CHAT_PROVIDER =
    "no signed-in provider serves a model; `splice status` lists the providers and their logins"
