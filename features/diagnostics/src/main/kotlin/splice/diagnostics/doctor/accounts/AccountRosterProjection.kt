// NEW: doctor and status project Accounts' authoritative roster, without retaining its private fields.
package splice.diagnostics.doctor.accounts

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.jsonObject
import splice.accounts.claude.ClaudeLoginPlaceId
import splice.accounts.pool.HeadAccountPoolView
import splice.accounts.pool.HeadAccountQuota
import splice.accounts.pool.HeadAccountView
import splice.accounts.pool.HeadNextTarget
import splice.core.util.Cancellables
import splice.core.util.HandledFailures
import splice.core.util.JsonScalars
import splice.diagnostics.doctor.AccountPoolsRead
import splice.diagnostics.doctor.FIX_RESTART
import splice.diagnostics.doctor.NativeLoginHealth
import splice.upstream.credentials.AccountLabelPolicy

// why: one roster key is shared by account identity and refusal ownership.
internal const val ACCOUNT_LABEL_FIELD = "label"

// why: an Accounts name longer than this is cut, so one status line stays one line.
private const val NAME_CHARS = 48

internal class AccountRosterProjection {
    private val pools = AccountPoolProjection()
    private val headKey = Regex("[A-Za-z0-9][A-Za-z0-9._-]*")
    private val refusals = RosterRefusals()

    fun read(body: String): AccountPoolsRead = Cancellables.runCatchingCancellable { parse(body) }
        .getOrElse { failure ->
            HandledFailures.record("account_roster_projection.parse", failure)
            AccountPoolsRead.Unread(
                "the daemon's /api/accounts answered, but not with the account projection this build reads",
                FIX_RESTART,
            )
        }

    private fun parse(body: String): AccountPoolsRead.Read {
        val root = Json.parseToJsonElement(body).jsonObject
        val rows = requireNotNull(root["accounts"] as? JsonArray).filterIsInstance<JsonObject>()
        val byHead = rows.flatMap { row ->
            keysOf(row).map { it to row }
        }.groupBy({ it.first }, { it.second })
        val headMeta = (root["head_pools"] as? JsonObject)?.let { pools.parse(it.toString()) }.orEmpty()
        val providerMeta = (root["provider_pools"] as? JsonObject)?.let { pools.parse(it.toString()) }.orEmpty()
        val metadata = headMeta + providerMeta
        val views = byHead.mapValues { (head, roster) -> view(head, roster, metadata[head]) }
        val native = byHead.flatMap { (head, roster) -> roster.mapNotNull { native(head, it) } }
        return AccountPoolsRead.Read(
            pools = views,
            nativeLogins = native,
            lastRefusals = refusals.unkeyed(byHead),
            accountRefusals = refusals.keyed(byHead),
            accountNames = byHead.mapValues { (head, roster) -> names(head, roster) },
            accountRefs = byHead.mapValues { (head, roster) -> refs(head, roster) },
        )
    }

    private fun keysOf(row: JsonObject): List<String> {
        val heads = (row["heads"] as? JsonArray).orEmpty().mapNotNull { value ->
            (value as? JsonPrimitive)?.takeIf { it.isString }?.content?.takeIf(headKey::matches)
        }
        val providers = (row["gateway_labels"] as? JsonObject)?.keys.orEmpty().filter(headKey::matches)
        return (providers + heads).distinct()
    }

    private fun view(head: String, rows: List<JsonObject>, metadata: HeadAccountPoolView?): HeadAccountPoolView {
        val accounts = rows.mapNotNull { account(head, it, metadata) }.distinctBy { it.label }
        val carrying = rows.filter { JsonScalars.str(it, "carrying_request") == "true" }
        // With no request carried yet and no selection, the head is on the login its pool sends the next turn to.
        val selected = carrying.singleOrNull()?.let { selector(head, it) }
            ?: metadata?.selectedLabel ?: accounts.firstOrNull { it.selected }?.label
            ?: metadata?.nextTargetLabel?.takeIf { target -> accounts.any { it.label == target } }
        return HeadAccountPoolView(
            selected,
            accounts.map { it.copy(selected = it.label == selected) },
            metadata?.lastSwitch,
            selectionUnknown = (carrying.isEmpty() && metadata?.selectionUnknown == true) ||
                unsafeSelection(head, rows) ||
                (selected != null && accounts.none { it.label == selected }),
            pinnedLabel = metadata?.pinnedLabel,
            next = next(metadata),
            blockedUntilEpochSecondsByLabel = metadata?.blockedUntilEpochSecondsByLabel.orEmpty(),
        )
    }

    /** What the pool said of its next choice; a command whose pool sent nothing about itself has none. */
    private fun next(metadata: HeadAccountPoolView?): HeadNextTarget = metadata?.next ?: HeadNextTarget()

    /** Each login's Accounts name by its pool label: a name a person gave or splice's default ("Max 2"), never an
     *  email. Control characters are dropped, since the name is printed to a terminal. */
    private fun names(head: String, rows: List<JsonObject>): Map<String, String> = rows.mapNotNull { row ->
        val shown = JsonScalars.str(row, "display_name")?.filterNot(Char::isISOControl)?.trim()?.take(NAME_CHARS)
        selector(head, row)?.let { label -> shown?.takeIf(String::isNotEmpty)?.let { label to it } }
    }.toMap()

    /** The account each login is a login of, by its pool label: the ref its credential proved, where it proved one. */
    private fun refs(head: String, rows: List<JsonObject>): Map<String, String> = rows.mapNotNull { row ->
        val ref = JsonScalars.str(row, "ref")?.takeIf(String::isNotEmpty)
        selector(head, row)?.let { label -> ref?.let { label to it } }
    }.toMap()

    private fun unsafeSelection(head: String, rows: List<JsonObject>): Boolean =
        rows.count { JsonScalars.str(it, "carrying_request") == "true" } > 1 || rows.any {
            selector(head, it) == null &&
                (JsonScalars.str(it, "selected") == "true" || JsonScalars.str(it, "carrying_request") == "true")
        }

    private fun account(head: String, row: JsonObject, metadata: HeadAccountPoolView?): HeadAccountView? {
        val label = selector(head, row) ?: return null
        val single = JsonScalars.str(row, "single_login") == "true" && row["login_place"] !is JsonObject
        val available = JsonScalars.str(row, "available")?.toBooleanStrictOrNull()
            ?: (single && JsonScalars.str(row, "credential_present") == "true")
        val fields = row + mapOf(
            ACCOUNT_LABEL_FIELD to JsonPrimitive(label),
            "available" to JsonPrimitive(available),
            "selected" to JsonPrimitive(single || JsonScalars.str(row, "selected") == "true"),
        )
        return pools.account(JsonObject(fields))?.let { account ->
            val pooled = metadata?.accounts?.singleOrNull { it.label == account.label } ?: account
            if (row["login_place"] is JsonObject) {
                // Native presence and windows belong to Accounts' command-local reading, not the pool's usable-token cache.
                pooled.copy(
                    plan = account.plan,
                    quota = HeadAccountQuota(
                        fiveHour = pooled.quota.fiveHour.copy(
                            usedPercent = account.quota.fiveHour.usedPercent.takeUnless {
                                JsonScalars.str(row, "five_hour_current") == "false"
                            },
                            resetEpochSeconds = account.quota.fiveHour.resetEpochSeconds,
                        ),
                        sevenDay = pooled.quota.sevenDay.copy(
                            usedPercent = account.quota.sevenDay.usedPercent.takeUnless {
                                JsonScalars.str(row, "seven_day_current") == "false"
                            },
                            resetEpochSeconds = account.quota.sevenDay.resetEpochSeconds,
                        ),
                        observedAtEpochSeconds = account.quota.observedAtEpochSeconds,
                        sevenDayModels = account.quota.sevenDayModels,
                        // what the provider refused here is the pool's to say, whichever reading is shown
                        holds = pooled.quota.holds,
                    ),
                    credential = pooled.credential.copy(present = account.credential.present),
                )
            } else {
                pooled.copy(credential = pooled.credential.copy(present = account.credential.present))
            }
        }
    }

    private fun selector(head: String, row: JsonObject): String? {
        val gatewayLabels = row["gateway_labels"] as? JsonObject
        val labels = row["account_labels"] as? JsonObject
        val label = when {
            gatewayLabels?.containsKey(head) == true -> JsonScalars.str(gatewayLabels, head)
            labels?.containsKey(head) == true -> JsonScalars.str(labels, head)
            else -> JsonScalars.str(row, "selector_key") ?: JsonScalars.str(row, ACCOUNT_LABEL_FIELD)
        }
        return (label ?: "primary").takeIf(AccountLabelPolicy::isSelector)
    }

    private fun native(head: String, row: JsonObject): NativeLoginHealth? {
        val place = (row["login_place"] as? JsonObject)?.let { JsonScalars.str(it, "id") } ?: return null
        val id = ClaudeLoginPlaceId.entries.singleOrNull { it.wire == place } ?: return null
        return NativeLoginHealth(
            head,
            id,
            expired = JsonScalars.str(row, "refusal")?.startsWith("Access token expired.") == true,
            present = JsonScalars.str(row, "credential_present") == "true",
        )
    }
}
