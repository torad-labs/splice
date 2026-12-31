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
 * conversation, but only inherit them on the same branch of the same transcript.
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

    // Tool declarations can change between dispatch and callback. The individual receipt
    // determines whether its output is compatible, never whether its intent is visible.
    fun key(ask: DoorAgyAsk): ReceiptKey = ReceiptKey(
        digests.of(listOf("effects-v2", ask.conversationKey)),
        digests.of(listOf("effects-v2", ask.conversationKey, ask.turnRoot)),
        ask.transcript.said,
    )

    private fun forTools(ask: DoorAgyAsk, definitions: List<AnthropicToolDef>): ReceiptKey {
        val tools = definitions.map { it.toString() }
        val scope = digests.of(listOf(ask.conversationKey) + tools)
        val id = digests.of(listOf(ask.conversationKey, ask.turnRoot) + tools)
        return ReceiptKey(scope, id, ask.transcript.said)
    }

    fun file(key: ReceiptKey): Path? = directory?.resolve("${key.id}.json")

    /** Older journals keyed the whole declared surface, with or without documentation.
     * Only accept a matching digest. A prefix alone cannot prove conversation ownership. */
    fun legacy(ask: DoorAgyAsk): ReceiptKey? {
        if (directory == null) return null
        val keys = listOf(forTools(ask, DoorToolSurface(ask.tools).contracts()), forTools(ask, ask.tools)).distinct()
        keys.firstOrNull { Files.exists(checkNotNull(file(it))) }?.let { return it }
        for (key in keys) {
            val prior = readMarker(key.scope) ?: continue
            if (key.prefix.take(prior.prefix.size) == prior.prefix) {
                return key.copy(id = checkedTurn(key, prior))
            }
        }
        return null
    }

    private fun checkedTurn(key: ReceiptKey, earlier: Outstanding): String {
        check(earlier.turn.length == key.id.length && earlier.turn.all { it in "0123456789abcdef" })
        return earlier.turn
    }

    fun restore(key: ReceiptKey): Map<String, JsonObject> {
        val earlier = temporary[key.scope] ?: readMarker(key.scope) ?: return emptyMap()
        if (key.prefix.take(earlier.prefix.size) != earlier.prefix) return emptyMap()
        val folder = directory ?: return earlier.records
        return read(folder.resolve("${checkedTurn(key, earlier)}.json"))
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
        val data = readObject(marker)
        val turn = checkNotNull(JsonScalars.str(data, "turn"))
        val prefix = (data["prefix"] as JsonArray).map { checkNotNull(JsonScalars.str(it)) }
        return Outstanding(turn, prefix, emptyMap())
    }

    fun read(file: Path): Map<String, JsonObject> = readObject(file).mapValues { (_, entry) -> entry as JsonObject }

    private fun readObject(file: Path): JsonObject =
        checkNotNull(JsonScalars.objectOrNull(Json, Files.readString(file)))
}
