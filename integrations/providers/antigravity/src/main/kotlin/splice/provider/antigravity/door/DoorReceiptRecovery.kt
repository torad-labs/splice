package splice.provider.antigravity.door

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import splice.core.util.JsonScalars
import splice.core.util.JsonWire
import splice.storage.io.SecureFile
import java.nio.file.Files
import java.nio.file.Path
import java.util.concurrent.ConcurrentHashMap

internal data class ReceiptKey(val scope: String, val id: String, val prefix: List<String>)

/** A steer after a lost callback starts a different turn. Locate the unacknowledged receipts by
 * conversation and tool surface, but only inherit them on the same branch of the same transcript.
 * Persistent owners publish just the original turn digest and prefix, never a caller-provided path.
 * Engines without persistent storage keep the outstanding entries for the life of the engine. */
internal class DoorReceiptRecovery(root: Path? = null) {
    private val directory = root?.resolve("receipts")
    private val digests = DoorDigests()
    private val temporary = ConcurrentHashMap<String, Outstanding>()

    private data class Outstanding(
        val turn: String,
        val prefix: List<String>,
        val records: Map<String, JsonObject>,
    )

    fun key(ask: DoorAgyAsk): ReceiptKey {
        val tools = ask.tools.map { it.toString() }
        val scope = digests.of(listOf(ask.conversationKey) + tools)
        val id = digests.of(listOf(ask.conversationKey, ask.turnRoot) + tools)
        return ReceiptKey(scope, id, ask.transcript.said)
    }

    fun file(key: ReceiptKey): Path? = directory?.resolve("${key.id}.json")

    fun restore(key: ReceiptKey): Map<String, JsonObject> {
        val earlier = temporary[key.scope] ?: readMarker(key.scope) ?: return emptyMap()
        if (key.prefix.take(earlier.prefix.size) != earlier.prefix) return emptyMap()
        val folder = directory ?: return earlier.records
        check(earlier.turn.length == key.id.length && earlier.turn.all { it in "0123456789abcdef" })
        return read(folder.resolve("${earlier.turn}.json")).mapValues { (_, entry) -> entry as JsonObject }
    }

    fun remember(key: ReceiptKey, records: Map<String, JsonObject>, published: Boolean) {
        if (directory == null) {
            temporary[key.scope] = Outstanding(key.id, key.prefix, records.toMap())
        } else if (!published) {
            val marker = buildJsonObject {
                put("turn", key.id)
                put("prefix", JsonArray(key.prefix.map { JsonPrimitive(it) }))
            }
            // CREDENTIAL-WRITE-EXEMPT[2026-12-26]: hashes only, private like the receipt they identify.
            SecureFile.writeAtomic0600(directory.resolve("${key.scope}.pending"), JsonWire.string(marker))
        }
    }

    fun settled(key: ReceiptKey) {
        if (directory == null) {
            temporary.remove(key.scope)
        } else if (readMarker(key.scope)?.turn == key.id) {
            Files.deleteIfExists(directory.resolve("${key.scope}.pending"))
        }
    }

    private fun readMarker(scope: String): Outstanding? {
        val marker = directory?.resolve("$scope.pending") ?: return null
        if (!Files.exists(marker)) return null
        val data = read(marker)
        val turn = checkNotNull(JsonScalars.str(data, "turn"))
        val prefix = (data["prefix"] as JsonArray).map { checkNotNull(JsonScalars.str(it)) }
        return Outstanding(turn, prefix, emptyMap())
    }

    fun read(file: Path): JsonObject = checkNotNull(JsonScalars.objectOrNull(Json, Files.readString(file)))
}
