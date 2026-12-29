// Request reader for POST /api/server/configure: validates JSON field types before ServerChecks checks semantics.
package splice.app.control.server

import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.intOrNull
import splice.core.topology.ServerConfig
import splice.core.util.JsonScalars

internal data class ServerConfigureInput(
    val listen: String,
    val commands: List<String>,
    val admins: List<String>?,
    val tlsCert: OptionalText,
    val tlsKey: OptionalText,
    val drainSeconds: Int?,
    val start: Boolean,
) {
    fun applyTo(existing: ServerConfig): ServerConfig = existing.copy(
        listen = listen,
        commands = commands,
        admins = admins ?: existing.admins,
        tlsCert = if (tlsCert.present) tlsCert.value else existing.tlsCert,
        tlsKey = if (tlsKey.present) tlsKey.value else existing.tlsKey,
        drainSeconds = drainSeconds ?: existing.drainSeconds,
    )
}

internal data class OptionalText(val present: Boolean, val value: String?)

internal sealed class ServerConfigureParse {
    data class Valid(val input: ServerConfigureInput) : ServerConfigureParse()

    data class Invalid(val why: String) : ServerConfigureParse()
}

internal object ServerConfigureReader {
    fun read(body: JsonObject?): ServerConfigureParse =
        if (body == null) {
            ServerConfigureParse.Invalid("send a JSON object with listen and commands")
        } else {
            readFields(body)
        }

    private fun readFields(body: JsonObject): ServerConfigureParse {
        val listen = JsonScalars.str(body, FIELD_LISTEN)?.trim().orEmpty()
        val commands = stringList(body[FIELD_COMMANDS])
        val admins = optionalStringList(body, FIELD_ADMINS)
        val tlsCert = optionalText(body, FIELD_TLS_CERT)
        val tlsKey = optionalText(body, FIELD_TLS_KEY)
        val drain = optionalInt(body, FIELD_DRAIN_SECONDS)
        val start = optionalBoolean(body, FIELD_START)
        return when {
            commands == null -> ServerConfigureParse.Invalid("commands must be a JSON array of names, each a string")
            admins == null -> ServerConfigureParse.Invalid("admins must be a JSON array of emails, each a string")
            tlsCert == null -> ServerConfigureParse.Invalid("tls_cert must be a string path or null")
            tlsKey == null -> ServerConfigureParse.Invalid("tls_key must be a string path or null")
            drain == null -> ServerConfigureParse.Invalid("drain_seconds must be a whole number of seconds")
            start == null -> ServerConfigureParse.Invalid("start must be true or false")
            else -> ServerConfigureParse.Valid(
                ServerConfigureInput(listen, commands, admins.value, tlsCert, tlsKey, drain.value, start),
            )
        }
    }

    private fun optionalStringList(body: JsonObject, key: String): OptionalStrings? =
        if (key !in body) {
            OptionalStrings(null)
        } else {
            stringList(body[key])?.let(::OptionalStrings)
        }

    private fun stringList(element: JsonElement?): List<String>? {
        val array = element as? JsonArray ?: return null
        val out = mutableListOf<String>()
        for (item in array) {
            val text = (item as? JsonPrimitive)?.takeIf { it.isString }?.content?.trim() ?: return null
            if (text.isNotEmpty()) out += text
        }
        return out
    }

    private fun optionalText(body: JsonObject, key: String): OptionalText? {
        if (key !in body) return OptionalText(present = false, value = null)
        val raw = body[key]
        return when {
            raw == null || raw is JsonNull -> OptionalText(present = true, value = null)
            raw is JsonPrimitive && raw.isString ->
                OptionalText(present = true, value = JsonScalars.str(body, key)?.trim()?.ifEmpty { null })
            else -> null
        }
    }

    private fun optionalInt(body: JsonObject, key: String): OptionalInt? {
        if (key !in body) return OptionalInt(null)
        val raw = body[key]
        return when {
            raw == null || raw is JsonNull -> OptionalInt(null)
            else -> (raw as? JsonPrimitive)?.takeUnless { it.isString }?.intOrNull?.let(::OptionalInt)
        }
    }

    private fun optionalBoolean(body: JsonObject, key: String): Boolean? {
        if (key !in body) return true
        val raw = body[key]
        return when {
            raw == null || raw is JsonNull -> true
            else -> (raw as? JsonPrimitive)?.takeUnless { it.isString }?.booleanOrNull
        }
    }

    private data class OptionalInt(val value: Int?)

    private data class OptionalStrings(val value: List<String>?)
}

private const val FIELD_LISTEN = "listen"
private const val FIELD_COMMANDS = "commands"
private const val FIELD_ADMINS = "admins"
private const val FIELD_TLS_CERT = "tls_cert"
private const val FIELD_TLS_KEY = "tls_key"
private const val FIELD_DRAIN_SECONDS = "drain_seconds"
private const val FIELD_START = "start"
