package splice.hub.relay

import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import splice.hub.http.Rpc

/** A progress token is its client's own, and two sessions on one server may both send "1". The server gets the call's
 *  wire key in its place, so what it reports names one call, and the client reads its own token back. */
internal object ProgressTokens {
    fun of(request: JsonObject): JsonElement? =
        ((request[Rpc.PARAMS] as? JsonObject)?.get(META) as? JsonObject)?.get(TOKEN)

    fun outgoing(request: JsonObject, wireKey: String): JsonObject {
        val params = request[Rpc.PARAMS] as? JsonObject ?: return request
        val meta = (params[META] as? JsonObject)?.takeIf { TOKEN in it } ?: return request
        val renamed = JsonObject(meta + (TOKEN to JsonPrimitive(wireKey)))
        return JsonObject(request + (Rpc.PARAMS to JsonObject(params + (META to renamed))))
    }

    fun wireKey(progress: JsonObject): String? = Rpc.str(progress[Rpc.PARAMS] as? JsonObject, TOKEN)

    fun incoming(progress: JsonObject, token: JsonElement): JsonObject {
        val params = progress[Rpc.PARAMS] as? JsonObject ?: return progress
        return JsonObject(progress + (Rpc.PARAMS to JsonObject(params + (TOKEN to token))))
    }
}

private const val META = "_meta"
private const val TOKEN = "progressToken"
