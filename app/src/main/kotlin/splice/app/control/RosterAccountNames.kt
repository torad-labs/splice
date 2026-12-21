// Labels only. Request rows keep the account value they were written with;
// this names each one by the Accounts roster as it stands, so Requests and Usage show the label Accounts shows
// and group by its ref, and a row written with an email before refs existed is found by that ref.
package splice.app.control

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import splice.accounts.claude.ClaudeLoginPlacesSource
import splice.accounts.pool.AccountKind
import splice.accounts.pool.AccountNameKeys
import splice.accounts.pool.AccountNameStore
import splice.accounts.pool.SIGNED_OUT_WORD
import splice.core.auth.AccountRef
import splice.core.util.JsonScalars
import splice.usage.perf.HeadAccountNames
import splice.usage.perf.NamedAccount
import splice.usage.perf.RecordedAccounts

/** The Accounts roster as /api/accounts serves it: what every recorded login is named by. */
internal fun interface AccountRoster {
    suspend fun json(): String
}

internal class RosterAccountNames(
    /** The roster /api/accounts serves, read once per head per request. */
    private val roster: AccountRoster,
    private val logins: ClaudeLoginPlacesSource,
    /** The numbers unnamed logins keep, so a signed-out one still reads its own; null reads every one as signed out. */
    private val names: AccountNameStore? = null,
) : RecordedAccounts {
    private val json = Json { ignoreUnknownKeys = true }
    private val refShape = Regex("^[0-9a-f]{${AccountRef.CHARS}}$")
    private val uuidShape =
        Regex("^[0-9a-f]{8}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{12}$", RegexOption.IGNORE_CASE)

    override suspend fun forHead(head: String): HeadAccountNames {
        val byValue = HashMap<String, NamedAccount>()
        val keys = AccountNameKeys()
        rows(head).forEach { row ->
            val group = keys.group(row, head) ?: return@forEach
            val name = NamedAccount(group, JsonScalars.str(row, "display_name").orEmpty())
            keys.recordedAs(row, head).forEach { byValue.putIfAbsent(it, name) }
        }
        val places = logins()
        // why: accountLabel reads and parses the login files from disk, and this is asked once per request row under
        // the perf file lock, so a week of rows starved every Usage and Requests read (seen in a jstack). Each
        // distinct value is resolved once per read, a miss included: getOrPut would re-ask on every null.
        val resolved = HashMap<String, NamedAccount?>()
        return HeadAccountNames { recorded ->
            byValue[recorded] ?: if (recorded in resolved) {
                resolved[recorded]
            } else {
                (places?.accountLabel(head, recorded)?.let(byValue::get) ?: signedOut(recorded))
                    .also { resolved[recorded] = it }
            }
        }
    }

    private suspend fun rows(head: String): List<JsonObject> {
        val body = JsonScalars.objectOrNull(json, roster.json())
        val all = body?.get("accounts") as? JsonArray ?: return emptyList()
        return all.mapNotNull { it as? JsonObject }.filter { row ->
            (row["heads"] as? JsonArray).orEmpty().any { JsonScalars.str(it) == head }
        }
    }

    /** A login the roster no longer holds still never shows its email or id, nor its ref: it reads the number it was
     *  given while signed in ("Max 2"), or one it takes now among signed-out logins ("Signed-out account 2"), and
     *  keeps its ref so its rows stay one group. A key, or a label that names no person, stays as recorded. */
    private fun signedOut(recorded: String): NamedAccount? {
        val ref = when {
            refShape.matches(recorded) -> recorded
            '@' in recorded || uuidShape.matches(recorded) -> AccountRef.of(recorded)
            else -> return null
        }
        val shown = names?.numbered(mapOf(ref to AccountKind(null, SIGNED_OUT_WORD)))?.get(ref)
        return NamedAccount(ref, shown ?: SIGNED_OUT_WORD)
    }
}
