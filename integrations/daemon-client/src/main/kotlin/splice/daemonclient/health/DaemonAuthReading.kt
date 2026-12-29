package splice.daemonclient.health

import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.jsonPrimitive
import splice.core.auth.CredentialVerdict
import splice.core.auth.CredentialVerdictRead
import splice.core.util.JsonScalars
import splice.daemonclient.HeadAuthSeen

/** Only a daemon that sent no verdict predates verdicts. One that is sent but unreadable (a newer word, a dated state
 *  with no date) is not "nothing to verify" (V4-293). */
internal object DaemonAuthReading {
    fun read(head: JsonObject): HeadAuthSeen {
        val sent = head["verdict"]?.takeUnless { it is JsonNull }
        val verdict = sent as? JsonObject
        val read = CredentialVerdictRead().of(
            JsonScalars.str(verdict, "state"),
            JsonScalars.long(verdict, "at_epoch_ms"),
        )
        return HeadAuthSeen(
            present = head["present"]?.jsonPrimitive?.booleanOrNull == true,
            verdict = when (sent) {
                null -> CredentialVerdict.Held
                is JsonPrimitive, is JsonObject, is JsonArray -> read ?: CredentialVerdict.Unverified
            },
        )
    }
}
