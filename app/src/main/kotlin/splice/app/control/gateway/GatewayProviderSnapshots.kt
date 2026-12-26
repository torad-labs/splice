// Serializes per-provider gateway catalog summaries (active, desktop-only, and left-out) for `GET /api/gateway`.
package splice.app.control.gateway

import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonObjectBuilder
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonArray
import splice.app.desktop.DaemonDesktop
import splice.core.topology.ProviderFamilyRule
import splice.core.topology.gateway.BooksKeys
import splice.core.usage.QuotaFullWindow
import splice.desktop.catalog.DesktopLineup
import splice.desktop.catalog.DoorCatalog
import splice.desktop.catalog.LeftOut
import splice.desktop.catalog.ProviderPicker
import splice.desktop.catalog.ServedModel
import splice.head.ProviderHealth

internal data class ProviderSummary(
    val totalCount: Int,
    val servedCount: Int,
    val json: JsonObject,
)

internal class GatewayProviderSnapshots {
    private val familyRule = ProviderFamilyRule()

    fun build(
        daemon: DaemonDesktop,
        lineup: DesktopLineup,
        catalog: DoorCatalog,
    ): List<ProviderSummary> {
        val regular = catalog.gateway.byProvider.values.map { activeSummary(daemon, it, desktopOnly = false) }
        val desktopOnly = catalog.desktopOnly.byProvider.values.map { activeSummary(daemon, it, desktopOnly = true) }
        val leftOut = lineup.leftOut.map { entry -> leftOutSummary(daemon, lineup, entry) }
        return regular + desktopOnly + leftOut
    }

    private fun activeSummary(
        daemon: DaemonDesktop,
        picker: ProviderPicker,
        desktopOnly: Boolean,
    ): ProviderSummary {
        val provider = picker.provider
        val models = picker.models
        val selection = picker.selection
        val family = familyOf(daemon, provider.key)
        val full = provider.quotaFull()
        val accountDetail = full?.let {
            val window = if (it.window == QuotaFullWindow.FIVE_HOUR) "5h" else "7d"
            "Plan window full ($window)"
        } ?: "Ready"
        val servedCount = models.count { it.canonicalId in selection.servedIds }
        val json = buildJsonObject {
            put("key", provider.key)
            put("label", providerLabel(provider.key, family))
            put("family", family)
            put("auth_kind", provider.authKind)
            put("account_login", daemon.topology.providers[provider.key]?.auth?.accountLogin?.action)
            put("account_status", if (full != null) STATUS_QUOTA_FULL else STATUS_READY)
            put("account_detail", accountDetail)
            put("desktop_only", desktopOnly)
            put("books_key", provider.booksKey)
            provider.health()?.let {
                put("health", healthJson(it))
                putLeftOutFields(this, it.leftOutFields)
            }
            putPolicyFields(this, selection.policy)
            put("total_count", models.size)
            put("served_count", servedCount)
            putJsonArray("latest_ids") {
                selection.latestIds.forEach { add(JsonPrimitive(it)) }
            }
            putJsonArray("models") {
                models.forEach { add(modelRowJson(it, selection.servedIds, selection.latestIds)) }
            }
        }
        return ProviderSummary(models.size, servedCount, json)
    }

    /** The request fields its turns ran without because splice does not know them, most turns first. */
    private fun putLeftOutFields(builder: JsonObjectBuilder, fields: Map<String, Long>) {
        builder.putJsonArray("left_out_fields") {
            fields.entries.sortedByDescending { it.value }.forEach { (field, turns) ->
                add(
                    buildJsonObject {
                        put("field", field)
                        put("turns", turns)
                    },
                )
            }
        }
    }

    private fun putPolicyFields(
        builder: JsonObjectBuilder,
        rule: splice.models.catalog.ProviderModelPolicy,
    ) {
        builder.put("mode", rule.effectiveMode.wire)
        builder.putJsonArray("enabled_ids") { rule.enabledIds.forEach { add(JsonPrimitive(it)) } }
        builder.putJsonArray("disabled_ids") { rule.disabledIds.forEach { add(JsonPrimitive(it)) } }
    }

    private fun modelRowJson(
        servedModel: ServedModel,
        servedIds: Set<String>,
        latestIds: Set<String>,
    ): JsonObject {
        val canonicalId = servedModel.canonicalId
        return buildJsonObject {
            put("id", canonicalId)
            put("label", servedModel.fact.label)
            put("selector", servedModel.rows.firstOrNull()?.model ?: servedModel.gatewayId)
            put("gateway_id", servedModel.gatewayId)
            put("served", canonicalId in servedIds)
            put("is_latest", canonicalId in latestIds)
            put("context_window", servedModel.fact.contextWindow)
        }
    }

    private fun leftOutSummary(
        daemon: DaemonDesktop,
        lineup: DesktopLineup,
        leftOut: LeftOut,
    ): ProviderSummary {
        val rule = lineup.modelPolicy.forProvider(leftOut.provider)
        val family = familyOf(daemon, leftOut.provider)
        val auth = daemon.topology.providers[leftOut.provider]?.auth
        val json = buildJsonObject {
            put("key", leftOut.provider)
            put("label", providerLabel(leftOut.provider, family))
            put("family", family)
            put("auth_kind", auth?.kind)
            put("account_login", auth?.accountLogin?.action)
            put("account_status", STATUS_NEEDS_SIGNIN)
            put("account_detail", leftOut.reason)
            put("desktop_only", false)
            put("books_key", BooksKeys(daemon.topology).forProvider(leftOut.provider))
            put("mode", rule.effectiveMode.wire)
            putJsonArray("enabled_ids") { rule.enabledIds.forEach { add(JsonPrimitive(it)) } }
            putJsonArray("disabled_ids") { rule.disabledIds.forEach { add(JsonPrimitive(it)) } }
            put("total_count", 0)
            put("served_count", 0)
            putJsonArray("latest_ids") { }
            putJsonArray("models") { }
        }
        return ProviderSummary(0, 0, json)
    }

    /** The provider's error counters, under the names a head's /api/heads `health` uses, so one reader reads both. */
    private fun healthJson(health: ProviderHealth): JsonObject = buildJsonObject {
        put("localOriginErrors", health.localOriginErrors)
        put("providerErrors", health.providerErrors)
        put("provider_rate_limit_turns", health.rateLimit.providerTurns)
        put("cooldown_held_turns", health.rateLimit.heldTurns)
    }

    private fun familyOf(daemon: DaemonDesktop, providerKey: String): String? =
        daemon.topology.providers[providerKey]?.let { familyRule.of(providerKey, it) }

    private fun providerLabel(key: String, family: String?): String =
        FAMILY_LABELS[family?.lowercase()] ?: key.replaceFirstChar { it.uppercase() }
}

private val FAMILY_LABELS = mapOf(
    "anthropic" to "Claude",
    "openai" to "ChatGPT",
    "codex" to "ChatGPT",
    "xai" to "Grok",
    "grok" to "Grok",
    "moonshot" to "Kimi",
    "kimi" to "Kimi",
    "meta" to "Muse",
    "muse" to "Muse",
    "deepseek" to "DeepSeek",
    "openrouter" to "OpenRouter",
    "router" to "OpenRouter",
    "antigravity" to "Antigravity",
    "google" to "Antigravity",
    "gemini" to "Antigravity",
)

private const val STATUS_READY = "ready"
private const val STATUS_QUOTA_FULL = "quota_full"
private const val STATUS_NEEDS_SIGNIN = "needs_signin"
