// NEW: v0.4.0 FEATURES.md §8 — the JSON-RPC 2.0 shapes the MCP host reads and writes. Kept
// separate from transport and process code so id remapping — the one place a bug silently
// hands session A's answer to session B — is a handful of pure functions with their own tests.
package splice.control.mcp

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import splice.core.GATEWAY_VERSION
import splice.core.json.SpliceJson
import splice.core.util.HandledFailures
import splice.core.util.JsonScalars

private const val ID = "id"
private const val METHOD = "method"
private const val PARAMS = "params"
private const val VERSION_KEY = "jsonrpc"
private const val VERSION = "2.0"
private const val RPC_METHOD_NOT_FOUND = -32601

/** The notification that says a request is no longer wanted; a server that keeps MCP's rule sends no answer to it. */
internal const val CANCELLED_NOTIFICATION = "notifications/cancelled"

/** What a parsed message is; the host branches on this once and never re-inspects the object. */
internal enum class RpcKind { REQUEST, NOTIFICATION, RESPONSE, INVALID }

internal class JsonRpcCodec(private val json: Json = SpliceJson.ignoreUnknown) {

    fun parse(text: String): JsonObject? = try {
        json.parseToJsonElement(text) as? JsonObject
    } catch (failure: IllegalArgumentException) {
        HandledFailures.record("mcp.json_rpc.parse", failure)
        null
    }

    fun encode(obj: JsonObject): String = json.encodeToString(JsonObject.serializer(), obj)

    fun kind(msg: JsonObject): RpcKind {
        val id = msg[ID] ?: JsonNull
        val hasId = id != JsonNull
        val hasMethod = (msg[METHOD] as? JsonPrimitive)?.isString == true
        return when {
            !namesRequest(id) -> RpcKind.INVALID
            hasMethod -> if (hasId) RpcKind.REQUEST else RpcKind.NOTIFICATION
            hasId && ("result" in msg || "error" in msg) -> RpcKind.RESPONSE
            else -> RpcKind.INVALID
        }
    }

    /** MCP takes a string or a number as an id; a message without one reads as null. */
    private fun namesRequest(id: JsonElement): Boolean =
        id is JsonPrimitive && (id.isString || id.booleanOrNull == null)

    /** Whether [msg] is the result or the error of request [id], and not a request or an answer of another id. */
    fun answers(msg: JsonObject, id: JsonElement): Boolean = kind(msg) == RpcKind.RESPONSE && msg[ID] == id

    fun method(msg: JsonObject): String = JsonScalars.str(msg, METHOD).orEmpty()

    /** The message with its `id` replaced. */
    fun withId(msg: JsonObject, id: JsonElement): JsonObject = buildJsonObject {
        msg.forEach { (k, v) -> if (k != ID) put(k, v) }
        put(ID, id)
    }

    /** The cancel splice sends itself, for a request it stopped waiting for. */
    fun timedOutCancel(id: JsonElement): JsonObject = cancel(id, "no answer in time")

    fun cancel(id: JsonElement, reason: String): JsonObject = notification(
        CANCELLED_NOTIFICATION,
        buildJsonObject {
            put("requestId", id)
            put("reason", reason)
        },
    )

    /** `notifications/cancelled` carries the request id inside params; it must travel remapped too. */
    fun withCancelledRequestId(msg: JsonObject, id: JsonElement): JsonObject {
        val params = msg[PARAMS] as? JsonObject ?: return msg
        val remapped = buildJsonObject {
            params.forEach { (k, v) -> if (k != "requestId") put(k, v) }
            put("requestId", id)
        }
        return buildJsonObject {
            msg.forEach { (k, v) -> if (k != PARAMS) put(k, v) }
            put(PARAMS, remapped)
        }
    }

    fun result(id: JsonElement, result: JsonElement): JsonObject = buildJsonObject {
        put(VERSION_KEY, VERSION)
        put(ID, id)
        put("result", result)
    }

    fun error(id: JsonElement, code: Int, message: String): JsonObject = buildJsonObject {
        put(VERSION_KEY, VERSION)
        put(ID, id)
        put(
            "error",
            buildJsonObject {
                put("code", code)
                put("message", message)
            },
        )
    }

    fun request(id: JsonElement, method: String, params: JsonObject): JsonObject = buildJsonObject {
        put(VERSION_KEY, VERSION)
        put(ID, id)
        put(METHOD, method)
        put(PARAMS, params)
    }

    /** The host, not any one client, owns this context-independent handshake. */
    fun initializeRequest(id: Long): JsonObject = request(
        JsonPrimitive(id),
        "initialize",
        buildJsonObject {
            put("protocolVersion", "2025-11-25")
            // Roots are offered so a server that depends on them asks; the host answers none (serverReply).
            put("capabilities", buildJsonObject { put("roots", buildJsonObject {}) })
            put(
                "clientInfo",
                buildJsonObject {
                    put("name", "splice-mcp-host")
                    put("version", GATEWAY_VERSION)
                },
            )
        },
    )

    /** The host answers what it can for every client: `ping`, and `roots/list` with none, since a shared copy has no
     *  one client's roots. Sampling and elicitation are not offered, so a server asking for them is refused. */
    fun serverReply(msg: JsonObject): JsonObject {
        val id = msg.getValue(ID)
        return when (method(msg)) {
            "ping" -> result(id, buildJsonObject {})
            "roots/list" -> result(id, buildJsonObject { put("roots", JsonArray(emptyList())) })
            else -> error(id, RPC_METHOD_NOT_FOUND, "splice-mcp-host does not proxy server-initiated requests")
        }
    }

    fun notification(method: String, params: JsonObject? = null): JsonObject = buildJsonObject {
        put(VERSION_KEY, VERSION)
        put(METHOD, method)
        if (params != null) put(PARAMS, params)
    }
}
