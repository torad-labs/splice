// NEW: v0.4.0 FEATURES.md §11 — the account pools as the CLI sees them out of process: the daemon's
// /api/accounts roster and per-head pool metadata (availability, plan windows, the last switch), read with
// the mgmt key and parsed into the control plane's own view type. The projection carries no
// credential, raw account id, e-mail or path, and this reader keeps only the fields it names.
package splice.diagnostics.doctor.accounts

import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.jsonObject
import splice.accounts.pool.HeadAccountCredential
import splice.accounts.pool.HeadAccountHolds
import splice.accounts.pool.HeadAccountPoolView
import splice.accounts.pool.HeadAccountQuota
import splice.accounts.pool.HeadAccountSwitchView
import splice.accounts.pool.HeadAccountView
import splice.accounts.pool.HeadAccountWindow
import splice.accounts.pool.HeadNextTarget
import splice.core.json.SpliceJson
import splice.core.usage.PlanLimit
import splice.core.usage.QuotaJson
import splice.core.util.Cancellables
import splice.core.util.EnvReader
import splice.core.util.HandledFailures
import splice.core.util.JsonScalars
import splice.core.util.SafeFailureText
import splice.core.wire.HttpStatus
import splice.daemonclient.MgmtKeyFile
import splice.daemonclient.MgmtKeyRead
import splice.diagnostics.doctor.AccountPoolsRead
import splice.diagnostics.doctor.FIX_LOGS
import splice.diagnostics.doctor.FIX_RESTART
import splice.http.HttpClients
import splice.upstream.credentials.AccountLabelPolicy
import splice.upstream.credentials.AccountSwitchReason
import java.net.URI
import java.net.http.HttpClient
import java.net.http.HttpRequest
import java.net.http.HttpResponse
import java.time.Duration

private const val READ_TIMEOUT_S = 5L

// The mgmt-key check (DoctorHeadChecks.mgmtKeyCheck) already diagnoses a missing or unreadable key
// with its own remedy; this read names the cause and points there rather than restating the fix.
private const val NO_KEY = "this shell's state dir holds no management key, so the daemon's accounts " +
    "were not asked; splice doctor's mgmt-key check names the fix"
private const val KEY_REFUSED = "the daemon refused this shell's management key (HTTP 401): it holds " +
    "another, so the two resolve different state dirs or the key changed after the daemon started"
private const val OTHER_SHAPE = "the daemon's /api/accounts answered, but not with the account projection " +
    "this build reads, so the daemon runs another version"

public fun interface AccountPoolRead {
    public operator fun invoke(port: Int, env: EnvReader): AccountPoolsRead
}

public class JdkAccountPoolRead(
    private val client: HttpClient = HttpClients().jdk(),
) : AccountPoolRead {
    private val projection = AccountRosterProjection()

    override fun invoke(port: Int, env: EnvReader): AccountPoolsRead = when (val key = MgmtKeyFile().read(env)) {
        is MgmtKeyRead.Present -> ask(port, key.key)
        MgmtKeyRead.Absent -> AccountPoolsRead.Unread(NO_KEY, null)
        is MgmtKeyRead.Unreadable -> AccountPoolsRead.Unread(
            "this shell's management key could not be read (${key.reason}), so the daemon's accounts " +
                "were not asked; splice doctor's mgmt-key check names the fix",
            null,
        )
    }

    private fun ask(port: Int, key: String): AccountPoolsRead {
        val request = HttpRequest.newBuilder(URI("http://127.0.0.1:$port/api/accounts"))
            .timeout(Duration.ofSeconds(READ_TIMEOUT_S))
            .header("Authorization", "Bearer $key")
            .GET()
            .build()
        val reply = Cancellables.runCatchingCancellable { client.send(request, HttpResponse.BodyHandlers.ofString()) }
            .getOrElse { failure ->
                return AccountPoolsRead.Unread(
                    "the daemon's /api/accounts did not answer (${SafeFailureText.render(failure)})",
                    FIX_LOGS,
                )
            }
        return when (reply.statusCode()) {
            HttpStatus.OK -> parsed(reply.body())
            // Not a daemon with no pools: a read that FAILED, and the one no restart of ours can mend.
            HttpStatus.UNAUTHORIZED -> AccountPoolsRead.Unread(KEY_REFUSED, null)
            else -> AccountPoolsRead.Unread("the daemon's /api/accounts answered HTTP ${reply.statusCode()}", FIX_LOGS)
        }
    }

    /** Decode the public /api/accounts wire representation, including when supplied in process. */
    public fun parsed(body: String): AccountPoolsRead = projection.read(body)
}

/** The per-head account_pool metadata under /api/accounts head_pools, also read by legacy synthetic fixtures. */
internal class AccountPoolProjection {
    // SignInPlanner's portable wrapper shape: these keys become text and bare login arguments.
    private val headKey = Regex("[A-Za-z0-9][A-Za-z0-9._-]*")

    // a model id is printed to a terminal and sent in a notice, so only a plain one is kept
    private val modelId = Regex("[A-Za-z0-9][A-Za-z0-9._:/\\[\\]-]{0,127}")
    private val authExclusionReasons = setOf(
        "terminal_401",
        "credential_missing",
        "recovery_probe_in_flight",
    )

    /** Reads legacy pool fixtures; production roster readers use [parse] only for accompanying metadata. */
    fun read(body: String): AccountPoolsRead =
        Cancellables.runCatchingCancellable { AccountPoolsRead.Read(parse(body)) }
            .getOrElse { failure ->
                HandledFailures.record("account_pools.parse", failure)
                AccountPoolsRead.Unread(OTHER_SHAPE, FIX_RESTART)
            }

    fun parse(body: String): Map<String, HeadAccountPoolView> =
        SpliceJson.ignoreUnknown.parseToJsonElement(body).jsonObject.mapNotNull { (head, value) ->
            if (!headKey.matches(head)) return@mapNotNull null
            ((value as? JsonObject)?.get("account_pool") as? JsonObject)?.let { pool -> head to view(pool) }
        }.toMap()

    private fun view(pool: JsonObject): HeadAccountPoolView {
        val rawAccounts = (pool["accounts"] as? JsonArray).orEmpty().filterIsInstance<JsonObject>()
        val accounts = rawAccounts.mapNotNull(::account)
        val selectedLabel = label(pool, "selected_label")
        val selectionSupplied = pool["selected_label"]?.let { it != JsonNull } == true
        val missingSelection = selectionSupplied && accounts.none { it.label == selectedLabel }
        val droppedSelected = rawAccounts.any {
            JsonScalars.str(it, "selected") == "true" && label(it, "label") == null
        }
        return HeadAccountPoolView(
            selectedLabel = selectedLabel,
            accounts = accounts,
            lastSwitch = (pool["last_switch"] as? JsonObject)?.let(::switch),
            pinnedLabel = label(pool, "pinned_label"),
            next = HeadNextTarget(
                label(pool, "next_target_label"),
                JsonScalars.str(pool, "usual_model")?.takeIf(modelId::matches),
                (pool["asked_models"] as? JsonArray).orEmpty()
                    .mapNotNull { asked -> JsonScalars.str(asked)?.takeIf(modelId::matches) },
            ),
            selectionUnknown = missingSelection || droppedSelected,
            blockedUntilEpochSecondsByLabel = rawAccounts.mapNotNull { account ->
                val label = label(account, "label") ?: return@mapNotNull null
                JsonScalars.long(account, "blocked_until_epoch_seconds")?.let { label to it }
            }.toMap(),
        )
    }

    internal fun account(a: JsonObject): HeadAccountView? {
        val label = label(a, "label") ?: return null
        val authExclusion = authExclusion(a)
        return HeadAccountView(
            label = label,
            primary = JsonScalars.str(a, "primary") == "true",
            selected = JsonScalars.str(a, "selected") == "true",
            available = JsonScalars.str(a, "available") == "true",
            plan = JsonScalars.str(a, "plan"),
            quota = HeadAccountQuota(
                fiveHour = HeadAccountWindow(
                    usedPercent = JsonScalars.str(a, "five_hour_used_percent")?.toDoubleOrNull(),
                    resetEpochSeconds = JsonScalars.long(a, "five_hour_reset_epoch_seconds"),
                ),
                sevenDay = HeadAccountWindow(
                    usedPercent = JsonScalars.str(a, "seven_day_used_percent")?.toDoubleOrNull(),
                    resetEpochSeconds = JsonScalars.long(a, "seven_day_reset_epoch_seconds"),
                ),
                sevenDayModels = QuotaJson().models(a["seven_day_models"]),
                holds = HeadAccountHolds(models = heldModels(a["models_held"])),
            ),
            credential = HeadAccountCredential(
                present = credentialPresent(a),
                excludedUntilEpochMillis = authExclusion.first,
                exclusionReason = authExclusion.second,
            ),
        )
    }

    /** The models the pool holds the login out of, as the daemon's reply names them (HeldWords.modelWeeks). */
    private fun heldModels(held: JsonElement?): List<PlanLimit> =
        (held as? JsonArray).orEmpty().filterIsInstance<JsonObject>().mapNotNull { row ->
            JsonScalars.str(row, "model")?.let { model ->
                JsonScalars.long(row, "until_epoch_seconds")?.let { until ->
                    JsonScalars.str(row, "claim")?.let { claim -> PlanLimit(claim, until, model = model) }
                }
            }
        }

    private fun authExclusion(a: JsonObject): Pair<Long?, String?> {
        val reason = JsonScalars.str(a, "auth_exclusion_reason")
            ?.takeIf(authExclusionReasons::contains)
            ?: return null to null
        return JsonScalars.long(a, "auth_excluded_until_epoch_millis") to reason
    }

    /** Every pool row carries credential_present; a row without it is read as present, as it always was. */
    private fun credentialPresent(a: JsonObject): Boolean =
        JsonScalars.str(a, "credential_present")?.toBooleanStrictOrNull() ?: true

    private fun switch(s: JsonObject): HeadAccountSwitchView? {
        val from = label(s, "from") ?: return null
        val to = label(s, "to") ?: return null
        val reason = (s["reason"] as? JsonPrimitive)?.takeIf { it.isString }?.content
            ?.takeIf(AccountSwitchReason::isSafe)
        val at = JsonScalars.long(s, "at_epoch_millis") ?: 0L
        return reason?.let { HeadAccountSwitchView(from, to, it, at) }
    }

    /** A stale or foreign daemon is still a boundary: rejected labels never enter a printable view. */
    private fun label(obj: JsonObject, key: String): String? = (obj[key] as? JsonPrimitive)
        ?.takeIf { it.isString }?.content?.takeIf(AccountLabelPolicy::isSelector)
}
