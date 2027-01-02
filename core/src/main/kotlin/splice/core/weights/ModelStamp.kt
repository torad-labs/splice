// Which weights answered. A caller that needs one exact set of weights names it by digest in
// X-Torad-Requested-Model-SHA256, and a provider with `model_stamp = true` runs servers that say in each answer which
// weights they loaded: the `stamp` of the training platform's contract (contracts/schemas/common.schema.json). Only
// that stamp is evidence. The model's name, the request, a header the server sends and an earlier answer are not, so
// what none of them proves is said as `unknown`. A match says that the server reported the digest, and no more: the
// stamp's own `execution` and `attestation` are the caller's to check.
package splice.core.weights

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import splice.core.util.JsonScalars

/** The header a call names the weights it needs in: the SHA-256 of their ModelRef, as 64 lowercase hex digits. */
public const val REQUESTED_MODEL_HEADER: String = "X-Torad-Requested-Model-SHA256"

/** The header an answer says in which weights its server reported, or `unknown`. */
public const val SERVED_MODEL_HEADER: String = "X-Torad-Served-Model-SHA256"

/** What a call's [REQUESTED_MODEL_HEADER] says. */
public sealed class ModelPin {
    public data object None : ModelPin()

    /** Sent twice, or not one digest. */
    public data object Malformed : ModelPin()

    public data class Pinned(val digest: String) : ModelPin()
}

/** The weights one answer reported. */
public sealed class ServedWeights {
    /** As [SERVED_MODEL_HEADER] says it. */
    public abstract val header: String

    public data class Reported(val digest: String, val instance: String, val generation: Long) : ServedWeights() {
        override val header: String get() = digest
    }

    public data object Unknown : ServedWeights() {
        override val header: String get() = "unknown"
    }
}

/** Why an answer to a pinned call is withheld, by the [code] its client reads. */
public enum class Unproven(public val code: String) {
    /** The server reported other weights. */
    MISMATCH("model_mismatch"),

    /** The server did not say, or not readably, which weights answered. */
    UNKNOWN("model_unknown"),
}

/** The check on the answers of a provider whose servers stamp them, for a call that names [pin], or none. */
public data class StampRule(val pin: String?) {
    /** Why an answer that reported [served] is withheld; null when the call named no weights or these. */
    public fun unproven(served: ServedWeights): Unproven? = when {
        pin == null -> null
        served is ServedWeights.Reported -> Unproven.MISMATCH.takeIf { served.digest != pin }
        else -> Unproven.UNKNOWN
    }

    /** The log's account of one answer: what was asked and what was reported, apart. */
    public fun line(served: ServedWeights): String {
        val source = (served as? ServedWeights.Reported)
            ?.let { " instance=${it.instance} generation=${it.generation}" }.orEmpty()
        val outcome = unproven(served)?.code ?: "ok"
        return "model requested=${pin ?: "any"} served=${served.header} outcome=$outcome$source"
    }
}

/** Reads the two headers' sources: a call's pin and an answer's stamp. */
public class ModelStamps {
    private val digest = Regex("[0-9a-f]{64}")
    private val name = Regex("[A-Za-z0-9][A-Za-z0-9._:-]{0,199}")
    private val fields = setOf("execution", "model", "instance", "generation", "weakest_basis", "attestation")
    private val executions = setOf("live", "rehearsal")
    private val bases = setOf("memory", "load", "named")

    /** The pin in [values], every line the call sent of [REQUESTED_MODEL_HEADER]. */
    public fun pin(values: List<String>?): ModelPin {
        val lines = values.orEmpty()
        if (lines.isEmpty()) return ModelPin.None
        return lines.singleOrNull()?.takeIf(digest::matches)?.let(ModelPin::Pinned) ?: ModelPin.Malformed
    }

    /** The weights [payload] reports: a whole JSON answer, or the data of a stream's first event. */
    public fun served(payload: String): ServedWeights =
        JsonScalars.strictObjectOrNull(Json, payload)?.let { read(it[MODEL_STAMP_FIELD]) } ?: ServedWeights.Unknown

    /** What a later event's [payload] says of the weights again; null when it says nothing of them. */
    public fun restated(payload: String): ServedWeights? {
        if (MODEL_STAMP_FIELD !in payload) return null
        val event = JsonScalars.strictObjectOrNull(Json, payload) ?: return ServedWeights.Unknown
        return event[MODEL_STAMP_FIELD]?.let(::read)
    }

    /** The data of one server-sent [event], its lines joined; null for a comment or an event without data. */
    public fun data(event: String): String? = event.lineSequence().filter { it.startsWith(EVENT_DATA_LINE) }
        .joinToString("\n") { it.removePrefix(EVENT_DATA_LINE).trim() }
        .ifBlank { null }

    private fun read(element: JsonElement?): ServedWeights {
        val stamp = (element as? JsonObject)?.takeIf { it.keys == fields } ?: return ServedWeights.Unknown
        val generation = (stamp["generation"] as? JsonPrimitive)?.takeUnless { it.isString }?.content?.toLongOrNull()
            ?.takeIf { it >= 0 } ?: return ServedWeights.Unknown
        val stated = text(stamp, "execution") in executions && text(stamp, "weakest_basis") in bases
        val named = name.matches(text(stamp, "instance")) && digest.matches(text(stamp, "attestation"))
        val model = text(stamp, "model").takeIf(digest::matches) ?: return ServedWeights.Unknown
        return if (stated && named) {
            ServedWeights.Reported(model, text(stamp, "instance"), generation)
        } else {
            ServedWeights.Unknown
        }
    }

    private fun text(stamp: JsonObject, field: String): String = JsonScalars.strIfString(stamp[field])
}

private const val MODEL_STAMP_FIELD = "stamp"
private const val EVENT_DATA_LINE = "data:"
