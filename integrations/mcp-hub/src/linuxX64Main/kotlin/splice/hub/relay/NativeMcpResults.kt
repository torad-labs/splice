package splice.hub.relay

import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import splice.hub.http.JsonText
import splice.hub.http.Rpc
import splice.hub.io.Clock
import splice.hub.lifecycle.HubFiles

/** Writes the same schema-1 carrier the daemon reads. The native module deliberately has no JVM dependencies. */
class NativeMcpResults(files: HubFiles, private val clock: Clock) {
    private val directory = McpResultDirectory(files.toolResultsDir)
    private val report = files::say

    /** Whether the capture in hand has put its record in place, which no later failure takes back. */
    private var inPlace = false

    internal fun capture(identity: McpResultIdentity?, answer: JsonObject) {
        if (identity == null) return
        inPlace = false
        val outcome = McpResultOutcomes.fromReply(answer)
        try {
            directory.locked {
                if (outcome == null) {
                    invalidate(
                        identity.callbackId,
                    )
                } else {
                    publish(identity, outcome)
                }
            }
        } catch (failure: IllegalStateException) {
            val state = if (inPlace) {
                "incomplete (${failure::class.simpleName}); its record is in place but may not survive a crash"
            } else {
                "refused (${failure::class.simpleName}); no new receipt was published"
            }
            report("raw MCP result capture $state")
        } catch (failure: IllegalArgumentException) {
            report(
                "raw MCP result capture refused (${failure::class.simpleName}); its retained record was malformed",
            )
        } catch (failure: CharacterCodingException) {
            report(
                "raw MCP result capture refused (${failure::class.simpleName}); its retained bytes are invalid UTF-8",
            )
        }
    }

    private fun invalidate(callbackId: String) {
        directory.prune(clock.epoch())
        val name = McpResultHash.filename(callbackId)
        if (directory.read(name) != null) store(name, conflict(callbackId, clock.epoch()))
    }

    private fun store(name: String, record: JsonObject) {
        directory.write(name, Rpc.encode(record))
        inPlace = true
        directory.sync()
    }

    private fun publish(identity: McpResultIdentity, outcome: JsonObject) {
        val now = clock.epoch()
        directory.prune(now)
        val name = McpResultHash.filename(identity.callbackId)
        val record = buildJsonObject {
            put("schema", 1)
            identity.state().forEach { (key, value) -> put(key, value) }
            put("outcome", outcome)
            put(RESULT_CAPTURED_AT, now)
        }
        val previous = directory.read(name)?.let { JsonText.objectOrNull(it) ?: error("malformed MCP receipt") }
        check(previous?.get("conflict") != JsonPrimitive(true)) { "conflicting MCP captures" }
        if (previous == null) {
            store(name, record)
        } else if (previous - RESULT_CAPTURED_AT != record - RESULT_CAPTURED_AT) {
            store(name, conflict(identity.callbackId, now))
            report("raw MCP result capture refused; the callback has conflicting captures")
        }
        directory.prune(now)
    }

    private fun conflict(callbackId: String, now: Long): JsonObject = buildJsonObject {
        put("schema", 1)
        put("callbackId", callbackId)
        put("conflict", true)
        put(RESULT_CAPTURED_AT, now)
    }
}

private const val RESULT_CAPTURED_AT = "capturedAtMs"
