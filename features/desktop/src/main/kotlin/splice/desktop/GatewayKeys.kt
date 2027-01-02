// NEW: any-harness. How the gateway admits a client that speaks one of OpenAI's APIs (Chat Completions, Responses,
// the model list): by one of the keys the gateway holds, as it admits every caller, and refused in OpenAI's error
// shape, which is the one these clients read a message out of. A key the gateway does not hold is a 401: an OpenAI
// client reads that status as "my key is wrong", and Codex answers it by asking its key command again, which is the
// recovery a replaced key needs. (Claude Code's callers get a 400 for the same refusal, for a reason that is Claude
// Code's alone: DOOR_REFUSAL_STATUS.)
package splice.desktop

import io.ktor.server.application.ApplicationCall
import splice.core.wire.HttpStatus
import splice.http.RefusalShape
import splice.http.RefusalVoice

internal class GatewayKeys {
    /** The gateway's words to a client of OpenAI's APIs. */
    val voice = RefusalVoice(GATEWAY_ERROR_PREFIX, RefusalShape.OPENAI)

    /** [caller], whose key [call] presented, while its switch is on; null once [call] has been refused: with no key
     *  the gateway holds (a null [caller]), or saying how to open a caller's door that is shut. */
    suspend fun admitted(call: ApplicationCall, caller: DoorCaller?): DoorCaller? {
        if (caller == null) {
            voice.refuse(call, HttpStatus.UNAUTHORIZED, NO_GATEWAY_KEY)
            return null
        }
        val shut = caller.closed() ?: return caller
        voice.refuse(call, HttpStatus.FORBIDDEN, shut)
        return null
    }
}

/** What every refusal the gateway answers a client of OpenAI's APIs with starts with. */
private const val GATEWAY_ERROR_PREFIX: String = "splice gateway: "

private const val NO_GATEWAY_KEY =
    "this request's key is not one the Splice gateway holds: it takes the ChatGPT app's key, the terminal's and " +
        "Claude Desktop's; `splice launch chatgpt-desktop` gives the app its own"
