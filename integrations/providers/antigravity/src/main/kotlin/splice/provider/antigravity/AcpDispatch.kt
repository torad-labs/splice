// NEW: one ACP message classifier and session-update reader shared by DesktopSession and DoorAgySession.
package splice.provider.antigravity

import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import splice.core.util.JsonScalars

/** One classified incoming ACP message. */
internal sealed class AcpIncoming {
    data class Update(val update: JsonObject) : AcpIncoming()
    data class Permission(val id: JsonElement, val params: JsonObject) : AcpIncoming()
    data class Refused(val id: JsonElement, val method: String, val params: JsonObject) : AcpIncoming()
    data class Answer(val id: Long, val message: JsonObject) : AcpIncoming()
    data object Ignore : AcpIncoming()
}

/** Fields of a prompt answer (`stopReason`, failure code and usage). */
internal data class AcpResult(
    val stopReason: String?,
    val failure: String?,
    val usage: JsonObject?,
)

/** ONE dispatcher for the ACP methods both agy sessions read. */
internal class AcpDispatch {
    fun classify(msg: JsonObject): AcpIncoming {
        val method = JsonScalars.str(msg, "method")
        if (method == "session/update") return update(msg)
        val id = msg["id"] ?: return AcpIncoming.Ignore
        if (method == null) return answer(msg)
        return classifyMethod(method, id, msg)
    }

    private fun update(msg: JsonObject): AcpIncoming {
        val params = msg["params"] as? JsonObject ?: JsonObject(emptyMap())
        return (params["update"] as? JsonObject)?.let(AcpIncoming::Update) ?: AcpIncoming.Ignore
    }

    private fun answer(msg: JsonObject): AcpIncoming =
        JsonScalars.long(msg, "id")?.let { AcpIncoming.Answer(it, msg) } ?: AcpIncoming.Ignore

    private fun classifyMethod(method: String, id: JsonElement, msg: JsonObject): AcpIncoming {
        val params = msg["params"] as? JsonObject ?: JsonObject(emptyMap())
        return if (method == "session/request_permission") {
            AcpIncoming.Permission(id, params)
        } else {
            AcpIncoming.Refused(id, method, params)
        }
    }

    /** `stopReason`, a classified failure (including AGY_SIGN_IN on AUTH_REQUIRED), and the usage object. */
    fun result(message: JsonObject): AcpResult {
        val error = message["error"] as? JsonObject
        val result = message["result"] as? JsonObject
        val failure = error?.let {
            if (JsonScalars.int(it, "code") == AUTH_REQUIRED) AGY_SIGN_IN else "agy: ${JsonScalars.str(it, "message")}"
        } ?: if (result == null) "agy returned neither result nor error" else null
        return AcpResult(
            stopReason = JsonScalars.str(result, "stopReason"),
            failure = failure,
            usage = result?.get("usage") as? JsonObject,
        )
    }

    fun sessionUpdate(update: JsonObject): String? = JsonScalars.str(update, "sessionUpdate")

    fun contentText(update: JsonObject): String =
        JsonScalars.str(update["content"] as? JsonObject, "text").orEmpty()

    fun usageUsed(update: JsonObject): Long? = JsonScalars.long(update, "used")

    fun usageSize(update: JsonObject): Long? = JsonScalars.long(update, "size")

    /** Every session update is heard by the session before its payload is rendered. */
    fun heard(session: AgySession?, update: JsonObject) {
        session?.heard(update)
    }
}
