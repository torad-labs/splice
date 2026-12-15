package splice.app.gym

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.longOrNull
import splice.core.turn.GYM_TOOL_POLICY
import splice.core.turn.ToolPolicyParseResult
import splice.core.turn.ToolSurfacePolicy
import splice.core.turn.ToolSurfacePolicyCodec
import splice.core.util.JsonScalars
import splice.core.util.JsonWire
import splice.server.caller.GymPrincipal

// Absorb ordinary bursts without allocating the maximum queue for every episode.
internal const val DEFAULT_EPISODE_CAPACITY = 1024L

// Bound retained tickets even for a management client that never reads.
internal const val MAX_CAPACITY = 4096L

// Allow opaque owner and account identifiers, not arbitrary documents.
private const val MAX_BINDING_LENGTH = 256

/** Strict control document. An unrecognized ingress cannot become a new observation authority. */
internal class GymEnrollment private constructor(
    private val body: JsonObject,
    val toolPolicy: ToolSurfacePolicy? = null,
) {
    val run: String = string("run_id")
    val episode: String = string("episode_id")
    val ingress: String = string("ingress")
    val session: String = string("session_id")
    val owner: String = string("launch_owner")
    val pid: Long = number("launcher_pid") ?: 0L
    private val size = if ("queue_capacity" in body) number("queue_capacity") else DEFAULT_EPISODE_CAPACITY
    val capacity: Int get() = checkNotNull(size).toInt()
    val principal: GymPrincipal? = if (ingress == NATIVE) {
        GymPrincipal(string("key_id"), string("person"), string("command"))
    } else {
        null
    }

    private fun string(key: String): String = JsonScalars.strIfString(body[key])

    private fun number(key: String): Long? {
        val value = (body[key] as? JsonPrimitive)?.takeUnless { it.isString } ?: return null
        return value.longOrNull?.takeIf { it.toString() == value.content }
    }

    private fun valid(): Boolean {
        val specific = when (ingress) {
            NATIVE -> nativeFields
            GYM_MESSAGES -> setOf("session_id")
            else -> emptySet()
        }
        val validNames = specific.all { name -> Reader.validField(string(name)) }
        return listOf(
            body.keys.all { it in common || it in specific },
            gymUuid.matches(run),
            gymUuid.matches(episode),
            ingressName.matches(ingress),
            pid > 1,
            size != null && size in 1..MAX_CAPACITY,
            validNames,
            specific.isEmpty() || gymUuid.matches(session),
        ).all { it }
    }

    object Reader {
        fun validField(value: String): Boolean =
            value.isNotBlank() && value.length <= MAX_BINDING_LENGTH && value.none(Char::isISOControl)

        fun parse(text: String): GymEnrollment? {
            val body = JsonScalars.strictObjectOrNull(Json, text) ?: return null
            val binding = when {
                GYM_TOOL_POLICY in body -> withPolicy(body)
                JsonWire.byteSize(text) <= GYM_LINE_BYTES -> GymEnrollment(body)
                else -> null
            }
            return binding?.takeIf { it.valid() }
        }

        private fun withPolicy(body: JsonObject): GymEnrollment? =
            when (val parsed = ToolSurfacePolicyCodec.parse(body[GYM_TOOL_POLICY])) {
                is ToolPolicyParseResult.Valid -> GymEnrollment(body, parsed.policy)
                is ToolPolicyParseResult.Invalid -> null
            }
    }
}

internal const val NATIVE = "native_chat"
internal const val GYM_MESSAGES = "messages"
internal val gymUuid = Regex("[0-9a-f]{8}-[0-9a-f]{4}-4[0-9a-f]{3}-[89ab][0-9a-f]{3}-[0-9a-f]{12}")
private val ingressName = Regex("[a-z][a-z0-9_]{0,31}")
private val common = setOf("run_id", "episode_id", "launcher_pid", "ingress", "queue_capacity", GYM_TOOL_POLICY)
private val nativeFields = setOf("session_id", "launch_owner", "command", "key_id", "person")
