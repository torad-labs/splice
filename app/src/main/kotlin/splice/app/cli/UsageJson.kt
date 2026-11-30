// NEW (Nov 13, 2026): `splice usage --json`, every provider's logins with their plan windows as one JSON document on
// one line, for a program to read when it needs them. A program beside splice read two of Claude Code's own files for
// this, which stopped on Nov 10 when sessions began posting their status line to the daemon; this is the read splice
// offers in their place. Only the daemon holds the readings, so the verb asks it for the gateway's lineup and for the
// accounts reply the console draws from, and keeps what a reader needs of each login. Within one `version`, fields
// are only added. Version 2 (Nov 30, 2026, 0.7.0): one entry per provider the gateway knows, where version 1 had one
// per head and left out every provider no head ran.
package splice.app.cli

import kotlinx.serialization.SerializationException
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import splice.accounts.availability.AccountAvailability
import splice.accounts.availability.AccountStatusView
import splice.core.terminal.TerminalOutput
import splice.core.util.EnvReader
import splice.core.util.HandledFailures
import splice.core.util.JsonWire
import splice.core.util.LocalTimeText
import splice.daemonclient.ControlPlaneClient
import splice.daemonclient.MgmtKeyRead
import splice.daemonclient.gateway.GatewayLineup
import splice.daemonclient.gateway.GatewayProvider
import splice.daemonclient.gateway.GatewayRead
import splice.daemonclient.gateway.GatewaySource
import splice.daemonclient.gateway.LoopbackGateway
import java.util.concurrent.TimeUnit

/** `splice usage --json`: [output] takes the one document, [errors] the one line said when there is none. */
internal class UsageJson(
    private val output: TerminalOutput,
    private val errors: TerminalOutput,
    times: LocalTimeText = LocalTimeText(),
    private val gateway: GatewaySource = LoopbackGateway(),
) {
    private val availability = AccountAvailability(times)

    /** Asks the running daemon and prints its answer. False when it gave none, which one line on [errors] says, and
     *  then [output] gets nothing. */
    fun print(envReader: EnvReader): Boolean {
        val port = AdminSupport.controlPort(envReader)
        val lineup = (gateway.read(port, envReader) as? GatewayRead.Read)?.lineup
        val key = (AdminSupport.readMgmtKey(envReader) as? MgmtKeyRead.Present)?.key
        val reply = key?.takeIf { lineup != null }
            ?.let { ControlPlaneClient.send("http://127.0.0.1:$port/api/accounts", "GET", it) }
            ?.takeIf { it.status in ControlPlaneClient.OK_RANGE }
        val document = reply?.let { document(it.body, checkNotNull(lineup)) }
        if (document == null) {
            errors.line("splice: the daemon gave no usage to print; `splice status` says whether it is running")
            return false
        }
        output.line(JsonWire.string(document))
        return true
    }

    /** The document of [accountsReply], the daemon's `GET /api/accounts`, over [lineup], the gateway's providers, or
     *  null when it is not that reply. One entry per provider with a login, in the gateway's order; a login of a
     *  provider the lineup does not hold is listed after them under that provider. A login the daemon names no
     *  provider for, which only a head held, is not listed. */
    internal fun document(
        accountsReply: String,
        lineup: GatewayLineup,
        nowSeconds: Long = TimeUnit.MILLISECONDS.toSeconds(System.currentTimeMillis()),
    ): JsonObject? {
        val reply = try {
            Json.parseToJsonElement(accountsReply) as? JsonObject
        } catch (failure: SerializationException) {
            HandledFailures.record("cli.usage_json.parse_accounts", failure)
            null
        }
        val rows = (reply?.get("accounts") as? JsonArray)?.filterIsInstance<JsonObject>() ?: return null
        val pools = reply["head_pools"] as? JsonObject
        val claimed = lineup.providers.associateWith { provider -> rows.filter { ownedBy(it, provider) } }
        val unclaimed = rows.filter { row -> lineup.providers.none { ownedBy(row, it) } }
            .mapNotNull { row -> providerField(row)?.let { it to row } }
            .groupBy({ it.first }, { it.second })
            .map { (key, logins) -> GatewayProvider(key, leftOut = NOT_IN_LINEUP) to logins }
        return buildJsonObject {
            put("version", USAGE_DOCUMENT_VERSION)
            put(
                "providers",
                buildJsonArray {
                    (claimed.toList() + unclaimed).forEach { (provider, logins) ->
                        if (logins.isNotEmpty()) add(entry(provider, logins, pools, nowSeconds))
                    }
                },
            )
        }
    }

    /** Whether [row] is a login of [provider]: the provider the daemon names it for, else a key it is kept under. */
    private fun ownedBy(row: JsonObject, provider: GatewayProvider): Boolean =
        providerField(row)?.let { it == provider.key } ?: keysOf(row).any { it in provider.keys }

    private fun providerField(row: JsonObject): String? =
        (row["provider"] as? JsonPrimitive)?.takeIf { it.isString }?.content?.takeIf(String::isNotBlank)

    /** The keys the daemon keeps [row]'s login under (its reply's `heads` field): a provider's books key. */
    private fun keysOf(row: JsonObject): List<String> = (row["heads"] as? JsonArray).orEmpty()
        .mapNotNull { (it as? JsonPrimitive)?.takeIf { head -> head.isString }?.content }

    /** One provider: `next` is the login its next request goes to, where the provider has several, and `next_model`
     *  the model that answer is for: the one most of its recent turns asked for, null until a turn has named one. A
     *  login can be out of one model's week and still serve the others, so a turn of another model may go to another
     *  login. Which login a running session is on is that session's own fact, and is not here. */
    private fun entry(
        provider: GatewayProvider,
        logins: List<JsonObject>,
        pools: JsonObject?,
        nowSeconds: Long,
    ): JsonObject {
        // The daemon keeps a provider's pool under the key its logins name: its books key.
        val pool = logins.flatMap(::keysOf).firstOrNull { it in provider.keys } ?: provider.key
        val selection = (pools?.get(pool) as? JsonObject)?.get("account_pool") as? JsonObject
        val evaluated = availability.evaluateHead(pool, logins, pools, nowSeconds = nowSeconds)
        return buildJsonObject {
            put("provider", provider.key)
            put("label", provider.label)
            put("served", provider.served)
            put("left_out", provider.leftOut)
            put("next", field(selection, "next_target_label"))
            put("next_model", field(selection, "usual_model"))
            put("status", evaluated.status.wire)
            put("open_accounts", evaluated.counts.open)
            put("total_accounts", evaluated.counts.total)
            put("earliest_reset_epoch_seconds", evaluated.earliestResetEpochSeconds)
            put(
                "accounts",
                buildJsonArray {
                    logins.zip(evaluated.accounts).forEach { (row, status) -> add(account(row, pool, status)) }
                },
            )
        }
    }

    /** One login kept under [head]: `label` is the name the provider's pool knows it by, which is what `next` holds
     *  (null for a provider with one login), `name` the one the console shows. `held` lists the models it cannot
     *  serve yet, and until when. */
    private fun account(row: JsonObject, head: String, status: AccountStatusView): JsonObject = buildJsonObject {
        put("label", label(row, head))
        put("name", field(row, "display_name"))
        put("kind", field(row, "kind"))
        put("plan", field(row, "plan"))
        put("five_hour", window(row, "five_hour"))
        put("seven_day", window(row, "seven_day"))
        put("models", buildJsonArray { objects(row, "seven_day_models").forEach { add(modelWeek(it)) } })
        put("held", buildJsonArray { objects(row, "models_held").forEach { add(hold(it)) } })
        put("observed_at_epoch_seconds", field(row, "observed_at_epoch_seconds"))
        put("available", status.available)
        put("unavailable_reason", status.unavailableReason)
    }

    /** The name [head]'s pool knows this login by: the head's own label for a login several commands share, then
     *  the selector of the login Claude Code itself signed in (`native:<place>`), then the row's label. Until Nov 13,
     *  2026 the row's label stood alone, and `next` named a login no account of the command carried. */
    private fun label(row: JsonObject, head: String): JsonElement {
        val own = (row["account_labels"] as? JsonObject)?.get(head)
        return listOf(own, row["selector_key"], row["label"]).firstOrNull { it != null && it !is JsonNull } ?: JsonNull
    }

    /** One plan window of [row], or null where its provider gave no reading of it. `current` is false once the
     *  window's reset has passed and no newer reading has come. */
    private fun window(row: JsonObject, name: String): JsonElement {
        val used = field(row, "${name}_used_percent")
        if (used is JsonNull) return JsonNull
        return buildJsonObject {
            put(USAGE_USED, used)
            put(USAGE_RESETS, field(row, "${name}_reset_epoch_seconds"))
            put("current", field(row, "${name}_current"))
        }
    }

    /** One model's own week on a login, for a plan that counts a model apart from the whole week. */
    private fun modelWeek(week: JsonObject): JsonObject = buildJsonObject {
        put(USAGE_MODEL, field(week, USAGE_MODEL))
        put(USAGE_USED, field(week, USAGE_USED))
        put(USAGE_RESETS, field(week, "resets_at"))
    }

    private fun hold(held: JsonObject): JsonObject = buildJsonObject {
        put(USAGE_MODEL, field(held, USAGE_MODEL))
        put("until_epoch_seconds", field(held, "until_epoch_seconds"))
    }

    private fun objects(row: JsonObject, name: String): List<JsonObject> =
        (row[name] as? JsonArray).orEmpty().filterIsInstance<JsonObject>()

    private fun field(of: JsonObject?, name: String): JsonElement = of?.get(name) ?: JsonNull
}

// why: the shape of the document. A reader checks it, and it moves only when a field changes its meaning or goes; a
// field added leaves it as it is. 2 since Nov 30, 2026: `providers` took the place of the per-head `commands`.
private const val USAGE_DOCUMENT_VERSION = 2

// Why a login's provider is not served when the gateway's lineup does not name it.
private const val NOT_IN_LINEUP = "the gateway does not serve it"

private const val USAGE_USED = "used_percent"
private const val USAGE_RESETS = "resets_at_epoch_seconds"
private const val USAGE_MODEL = "model"
