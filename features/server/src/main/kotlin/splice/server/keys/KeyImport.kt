package splice.server.keys

import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import kotlinx.serialization.SerializationException
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import splice.core.topology.ServerKeyFormat
import splice.core.topology.identity.ServerOwnerIds
import splice.core.util.HandledFailures
import splice.server.profile.IMPORT_SOURCE
import splice.server.profile.ServerKey
import java.time.Instant
import java.time.format.DateTimeParseException

/** Optional human-readable labels carried alongside an imported key hash. */
internal data class KeyImportLabels(
    val device: String? = null,
    val name: String? = null,
    val team: String? = null,
)

/** Authority to admit one existing key, without revealing any part beyond its public prefix. */
internal class KeyImport(
    val person: String,
    private val prefix: String,
    private val hash: String,
    private val expiresAt: Long? = null,
    private val revokedAt: Long? = null,
    private val labels: KeyImportLabels = KeyImportLabels(),
    val mappedFrom: String? = null,
) {
    val team: String? get() = labels.team

    fun row(now: Long): ServerKey = ServerKey(
        KeyIdentity(prefix, hash, person, labels.name, IMPORT_SOURCE, labels.device),
        KeyLifecycle(createdAt = now, expiresAt = expiresAt, revokedAt = revokedAt),
    )
}

internal object KeyImportReader {
    private val digest = Regex("[a-fA-F0-9]{64}")

    fun read(body: JsonObject?): KeyImport? {
        val wire = body?.let(::decode) ?: return null
        val person = ServerOwnerIds.read(wire.person) ?: return null
        val validKey = ServerKeyFormat.validImportedPrefix(wire.prefix) && digest.matches(wire.hash)
        return readLabels(wire)?.takeIf { validKey }?.let { imported(wire, person, it) }
    }

    private fun decode(body: JsonObject): Wire? = try {
        Json.decodeFromJsonElement(Wire.serializer(), body)
    } catch (failure: SerializationException) {
        HandledFailures.record("key_import.decode_wire", failure)
        null
    }

    private fun readLabels(wire: Wire): KeyImportLabels? {
        val device = parseLabel(wire.device)
        val name = parseLabel(wire.name)
        val team = parseTeam(wire.team)
        return if (listOf(device, name, team).all(ParsedLabel::ok)) {
            KeyImportLabels(device.value, name.value, team.value)
        } else {
            null
        }
    }

    private fun parseLabel(raw: String?): ParsedLabel {
        if (raw == null) return ParsedLabel(ok = true, value = null)
        val parsed = raw.trim().takeIf { it.length in 1..IMPORT_LABEL_MAX && it.none(Char::isISOControl) }
        return ParsedLabel(ok = parsed != null, value = parsed)
    }

    private fun parseTeam(raw: String?): ParsedLabel {
        if (raw == null) return ParsedLabel(ok = true, value = null)
        val parsed = raw.trim().takeIf { it.isNotEmpty() && it.none(Char::isISOControl) }
        return ParsedLabel(ok = parsed != null, value = parsed)
    }

    private fun imported(wire: Wire, person: String, labels: KeyImportLabels): KeyImport? {
        val target = wire.mapToPerson?.let { ServerOwnerIds.read(it) ?: return null }
        return try {
            KeyImport(
                target ?: person,
                wire.prefix,
                wire.hash.lowercase(),
                epoch(wire.expiresAt),
                epoch(wire.revokedAt),
                labels,
                mappedFrom = person.takeIf { target != null },
            )
        } catch (failure: DateTimeParseException) {
            HandledFailures.record("key_import.parse_timestamp", failure)
            null
        } catch (failure: ArithmeticException) {
            HandledFailures.record("key_import.timestamp_overflow", failure)
            null
        }
    }

    private fun epoch(time: String?): Long? = time?.let { Instant.parse(it).toEpochMilli() }

    private data class ParsedLabel(val ok: Boolean, val value: String?)

    @Serializable
    private data class Wire(
        val person: String,
        val prefix: String,
        val hash: String,
        @SerialName("expires_at") val expiresAt: String? = null,
        @SerialName("revoked_at") val revokedAt: String? = null,
        val team: String? = null,
        val device: String? = null,
        val name: String? = null,
        @SerialName("map_to_person") val mapToPerson: String? = null,
    ) {
        override fun toString(): String = "KeyImportWire(<redacted>)"
    }
}

// why: key names and device labels are operator-facing single-line labels; 64 characters matches SigninRoute and KeyApi.
private const val IMPORT_LABEL_MAX = 64
