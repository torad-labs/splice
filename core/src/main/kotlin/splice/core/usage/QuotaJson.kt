// NEW: the on-disk shape of a QuotaSnapshot (<head>-quota.json). Flat and forgiving: a missing
// or malformed file is "no snapshot yet", never a failed head.
package splice.core.usage

import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonObjectBuilder
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.addJsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.doubleOrNull
import kotlinx.serialization.json.longOrNull
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonArray
import kotlinx.serialization.json.putJsonObject
import splice.core.json.SpliceJson
import splice.core.util.JsonScalars
import splice.core.util.JsonWire

// why: the one spelling of a window's used share on disk and on the wire, for whole windows and per-model ones alike.
private const val USED = "used_percent"

// why: the one spelling of the epoch second a window refills, for whole windows and per-model ones alike.
private const val RESETS_AT = "resets_at"

public class QuotaJson {
    private val json = SpliceJson.ignoreUnknown

    /** [account] names whose reading this is, as `"account": {"ref": ..., "label": ...}`; a reader that does not know
     *  the member reads the windows as before. */
    public fun encode(snapshot: QuotaSnapshot, account: QuotaAccount? = null): String = JsonWire.string(
        buildJsonObject {
            snapshot.fiveHour?.let { w -> putJsonObject("five_hour") { window(this, w) } }
            snapshot.sevenDay?.let { w -> putJsonObject("seven_day") { window(this, w) } }
            snapshot.plan?.let { put("plan", it) }
            if (snapshot.models.isNotEmpty()) putModels(this, "models", snapshot.models)
            put("updated_at", snapshot.updatedAt)
            account?.let { a ->
                putJsonObject("account") {
                    put("ref", a.ref)
                    put("label", a.label)
                }
            }
        },
    )

    // Corrupt content is no snapshot until the next poll rewrites it (QuotaTracker.readFile).
    public fun decode(text: String): QuotaSnapshot? {
        val root = JsonScalars.objectOrNull(json, text) ?: return null
        return QuotaSnapshot(
            fiveHour = (root["five_hour"] as? JsonObject)?.let(::window),
            sevenDay = (root["seven_day"] as? JsonObject)?.let(::window),
            plan = (root["plan"] as? JsonPrimitive)?.takeIf { it.isString }?.content,
            updatedAt = (root["updated_at"] as? JsonPrimitive)?.longOrNull ?: 0L,
            models = models(root["models"]),
        ).takeIf { !it.isEmpty || it.answeredEmpty }
    }

    /** The per-model weekly windows as every surface writes them:
     *  `[{"model": "Opus", "used_percent": 41.0, "resets_at": 1791741600}]`, the reset only when it is known. */
    public fun putModels(into: JsonObjectBuilder, key: String, models: List<ModelQuota>) {
        into.putJsonArray(key) {
            models.forEach { m ->
                addJsonObject {
                    put("model", m.model)
                    put(USED, m.usedPercent)
                    m.resetsAt?.let { put(RESETS_AT, it) }
                }
            }
        }
    }

    /** The per-model weekly windows [putModels] wrote, read back; a row that is not one is left out. */
    public fun models(array: JsonElement?): List<ModelQuota> = (array as? JsonArray).orEmpty().mapNotNull(::model)

    private fun model(element: JsonElement): ModelQuota? {
        val obj = element as? JsonObject ?: return null
        val name = (obj["model"] as? JsonPrimitive)?.takeIf { it.isString }?.content ?: return null
        val resets = (obj[RESETS_AT] as? JsonPrimitive)?.longOrNull
        return used(obj)?.let { ModelQuota(name, it, resets) }
    }

    /** A quoted `"NaN"` or `"Infinity"` reads as a double, and JSON has no spelling to write it back with. */
    private fun used(obj: JsonObject): Double? = (obj[USED] as? JsonPrimitive)?.doubleOrNull?.takeIf(Double::isFinite)

    private fun window(into: JsonObjectBuilder, w: QuotaWindow) {
        into.put(USED, w.usedPercent)
        w.resetsAt?.let { into.put(RESETS_AT, it) }
        w.windowSeconds?.let { into.put("window_seconds", it) }
    }

    private fun window(obj: JsonObject): QuotaWindow? {
        return QuotaWindow(
            usedPercent = used(obj) ?: return null,
            resetsAt = (obj[RESETS_AT] as? JsonPrimitive)?.longOrNull,
            windowSeconds = (obj["window_seconds"] as? JsonPrimitive)?.longOrNull,
        )
    }
}
