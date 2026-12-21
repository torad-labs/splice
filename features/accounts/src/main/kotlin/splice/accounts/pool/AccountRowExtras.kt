// NEW: provider names and head pools come from their authoritative sources, separate from OAuth joining.
package splice.accounts.pool

import kotlinx.serialization.json.JsonObjectBuilder
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonArray
import kotlinx.serialization.json.putJsonObject
import splice.accounts.AccountHead

internal class AccountRowExtras(private val accounts: Map<String, AccountHead>) {
    /** Selection and hold facts stay per head even when credential-path joins combine roster rows. */
    fun pools(into: JsonObjectBuilder) {
        into.putJsonObject("head_pools") {
            accounts.values.forEach { head ->
                head.activePool?.let { pool ->
                    putJsonObject(head.key) {
                        AccountPoolJson().write(this, pool.view(null))
                        if (pool is HeadAccountResetSource) {
                            putJsonArray("reset_labels") {
                                pool.resetLabels().forEach { add(JsonPrimitive(it)) }
                            }
                        }
                    }
                }
            }
        }
    }

    fun write(
        into: JsonObjectBuilder,
        row: JoinedAccount,
        providers: Map<String, String>,
    ) {
        into.put("provider", row.gatewayLabels.keys.firstOrNull() ?: row.heads.firstNotNullOfOrNull { providers[it] })
        into.putJsonObject("gateway_labels") { row.gatewayLabels.forEach { (provider, label) -> put(provider, label) } }
        into.putJsonObject("account_labels") {
            row.labelsByHead.forEach { (head, label) -> put(head, label) }
        }
    }
}
