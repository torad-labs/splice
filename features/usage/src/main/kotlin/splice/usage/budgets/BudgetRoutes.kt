// NEW: V4-133, FEATURES.md §5/§6 — GET/PUT /api/budgets. "spend budgets per head and per day with
// warn and block", one of the table-stakes items the operator kept in.
//
//   GET /api/budgets   {budgets: Budget[], unreadable: string|null,
//                       wrong_rows: {command: string|null, reason: string}[], day_resets_at_epoch_ms: number|null,
//                       day_started_at_epoch_ms: number|null} —
//                       unreadable names why the list is empty when budgets.json does not parse (V4-296);
//                       every head runs unbudgeted then. wrong_rows are the rows of a hand-edited file that are not
//                       in force, each reason saying what holds for its command now. day_resets_at_epoch_ms is
//                       when the budget day next rolls over, as admission draws it, so a console on another
//                       clock draws the same day
//   PUT /api/budgets   body {budgets: Budget[]} -> the set as SAVED (console/src/entities/budget/api:
//                       "the store takes what the daemon now holds, rather than the request: a
//                       value the daemon clamped or refused must not read as applied")
//
// A BUDGET ROW WITH NO action IS FILLED FROM THE Knob-BACKED DEFAULT (Knob.BUDGET_DEFAULT_ACTION,
// "warn"), read live — never snapshotted — so an operator can tighten the default without a
// restart; this is the "a Knob-backed default" FEATURES.md §6 names for this route. A row that
// names its own action keeps it untouched.
//
// UNWIRED IS NOT EMPTY: no budget store answers 503 naming it, never an empty list — the same
// distinction /api/teams already draws (an empty budgets.json is legitimately "nothing budgeted",
// which is indistinguishable from an unwired daemon unless the two answer differently).
//
// BUDGETS ARE BY PROVIDER (usage-gateway-turns, Nov 30, 2026). Every turn runs through the gateway on its provider's
// runtime, whose ledger is keyed by the provider's books key, so a row caps the turns of the provider it names and of
// nothing else. Given [BudgetRoutes.providers], GET lists them as `providers` and says on each row whether it
// `applies`; a row naming no provider (a head's, written before heads went) says so in `not_applied` rather than
// reading as an unspent cap; and a PUT naming no provider is refused, naming the providers there are.
package splice.usage.budgets

import io.ktor.http.HttpStatusCode
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonArray
import splice.core.config.Knob
import splice.core.util.Cancellables
import splice.core.util.HandledFailures
import splice.http.JsonReply
import splice.storage.config.ConfigService
import splice.usage.UsageHeadLookup
import splice.usage.UsageHeads
import splice.usage.economics.UNPRICED_REASON
import splice.usage.perf.HeadPriceGap

/** The daemon's budget store, read per request because ControlPlane assigns it after
 *  construction — the same discipline [TeamSource] and [splice.topology.TopologyWriterSource] keep. */
public fun interface BudgetSource {
    public operator fun invoke(): BudgetStore?
}

internal const val BUDGETS_UNWIRED = "the daemon wired no budget store; /api/budgets cannot report it"

/** The PUT body's own row: [action] is OPTIONAL here (the Knob default fills it), unlike
 *  [Budget.action] which the store requires — the wire contract and the stored invariant are
 *  deliberately different types. */
@Serializable
private data class BudgetWire(
    val head: String,
    @SerialName("daily_usd") val dailyUsd: Double? = null,
    val action: String? = null,
)

/** The PUT body. [budgets] has no default: a body without it (a misspelled field) says nothing about the saved caps, and
 *  read as an empty list it would clear them all. An explicit empty list does clear them. */
@Serializable
private data class BudgetsWireBody(val budgets: List<BudgetWire>)

public class BudgetRoutes(
    private val source: BudgetSource,
    private val config: ConfigService,
    /** Where each command's billing is read, for the reason its turns with no price have none. */
    private val lookup: UsageHeadLookup? = null,
    /** The providers the gateway serves, by the key their books (and ledgers) are kept under; null checks no name. */
    private val providers: UsageHeads? = null,
) {
    private val json = Json {
        ignoreUnknownKeys = true
        encodeDefaults = true
    }

    public fun read(): JsonReply = read(null)

    /** The daemon passes its enforcement owner; an unwired or unpriced ledger never appears as zero spend. */
    public fun read(enforcement: BudgetEnforcement?): JsonReply = withStore { store ->
        val read = store.read()
        JsonReply(HttpStatusCode.OK, payloadJson(read, enforcement))
    }

    public fun write(body: String): JsonReply = write(body, null)

    /** Writes caps only. Spend remains a read of the same head-wide enforcement ledger. */
    public fun write(body: String, enforcement: BudgetEnforcement?): JsonReply = withStore { store ->
        // A body that is not JSON and a body of the wrong shape get the same answer, one 400 naming the shape
        // expected, so the failure has nothing more to say.
        val parsed = try {
            json.decodeFromString(BudgetsWireBody.serializer(), body)
        } catch (failure: IllegalArgumentException) {
            HandledFailures.record("budget_routes.parse_body", failure)
            null
        } ?: return@withStore refuse(HttpStatusCode.BadRequest, "the body must be {\"budgets\": [...]}")
        val budgets = parsed.budgets.map { row -> Budget(row.head, row.dailyUsd, row.action ?: defaultAction()) }
        val known = providerKeys()
        val unknown = budgets.map { it.head }.filter { known != null && it !in known }.distinct()
        if (unknown.isNotEmpty()) {
            return@withStore refuse(HttpStatusCode.BadRequest, notAProvider(unknown, known.orEmpty()))
        }
        Cancellables.runCatchingCancellable { store.replace(budgets) }.fold(
            onSuccess = { JsonReply(HttpStatusCode.OK, payloadJson(BudgetsRead(it, null), enforcement)) },
            onFailure = { failure ->
                refuse(HttpStatusCode.BadRequest, failure.message ?: "the budget write failed with no reason given")
            },
        )
    }

    private fun payloadJson(read: BudgetsRead, enforcement: BudgetEnforcement?): String = buildJsonObject {
        put("unreadable", read.unreadable)
        putJsonArray("wrong_rows") {
            read.wrongRows.forEach { row ->
                add(
                    buildJsonObject {
                        put("command", row.command)
                        put("reason", row.reason)
                    },
                )
            }
        }
        // The instant the budget day next rolls over, drawn where admission draws it. A console on another clock
        // computing its own midnight disagreed with the daemon (re-review, Oct 10); null when nothing is wired.
        put("day_resets_at_epoch_ms", enforcement?.dayResetsAtMs())
        put("day_started_at_epoch_ms", enforcement?.dayStartedAtMs())
        val known = providerKeys()
        known?.let { keys -> putJsonArray("providers") { keys.forEach { add(JsonPrimitive(it)) } } }
        putJsonArray("budgets") {
            read.budgets.forEach { budget ->
                val fields = json.encodeToJsonElement(Budget.serializer(), budget).jsonObject
                val spend = enforcement?.spending(budget.head)
                val row = buildJsonObject {
                    fields.forEach { (key, value) -> put(key, value) }
                    put("used_usd", spend?.usedUsd)
                    put("unpriced_turns", spend?.unpricedTurns)
                    put("failed_turns", spend?.failedTurns)
                    HeadPriceGap.wire(lookup, budget.head)?.let { put(UNPRICED_REASON, it) }
                    known?.let { keys ->
                        put("applies", budget.head in keys)
                        if (budget.head !in keys) put("not_applied", notAProvider(listOf(budget.head), keys))
                    }
                }
                add(row)
            }
        }
    }.toString()

    /** The keys a budget may name, read now; null when no provider list is wired, which checks no name. */
    private fun providerKeys(): List<String>? = providers?.all()?.map { it.key }

    private fun notAProvider(names: List<String>, known: List<String>): String =
        "no provider is named ${names.joinToString()}, so a budget on it caps nothing: " +
            "a budget caps the turns of the provider it names. " +
            "The providers: ${known.joinToString().ifEmpty { "none" }}"

    /** [Knob.BUDGET_DEFAULT_ACTION]'s live value — see the file header for why this reads live. */
    private fun defaultAction(): String =
        config.getConfig().asMap()[Knob.BUDGET_DEFAULT_ACTION.key] as? String
            ?: Knob.BUDGET_DEFAULT_ACTION.text()

    private inline fun withStore(block: (BudgetStore) -> JsonReply): JsonReply {
        val store = source() ?: return refuse(HttpStatusCode.ServiceUnavailable, BUDGETS_UNWIRED)
        return block(store)
    }

    private fun refuse(status: HttpStatusCode, message: String) =
        JsonReply(status, buildJsonObject { put("error", message) }.toString())
}
