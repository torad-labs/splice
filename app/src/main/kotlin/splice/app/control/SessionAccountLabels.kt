// NEW: Oct 12, 2026 — which login each session's requests carry, out of SessionsWiring for the concentration law.
package splice.app.control

import kotlinx.serialization.json.JsonObjectBuilder
import kotlinx.serialization.json.put
import splice.accounts.pool.HeadAccountSessionChoice
import splice.accounts.pool.HeadAccountSessionSource
import splice.accounts.pool.HeadAccountSessions
import splice.core.auth.CLIENT_AUTH_KIND
import splice.core.topology.AuthKindRegistry
import splice.sessions.http.SessionAccountOf
import splice.sessions.http.SessionAccountSwitch
import splice.sessions.registry.SessionRecord
import splice.sessions.registry.SessionRoute
import splice.usage.sources.PerfRowsFileSource
import splice.usage.sources.PerfSessionAccountIndex

/** The label a single-login head's one login is filed under: its requests' perf rows (TurnDriveFactory's fallback
 *  account label) and its quota (HeadQuotaPolling) both use it, and the Accounts roster shows that login as the head's
 *  single_login row. */
private const val SINGLE_LOGIN_LABEL = "primary"

/** The stable label of the login a session's requests on its head carry, the one the Accounts roster and the perf
 *  rows use, so the console names it from the head plus this label. A client session reads the native place or
 *  added-account label proved by its own newest sent credential, or null when no login matches. Never another
 *  session's choice, the head's current selection, or a pool decision the request did not use. A door session has no
 *  head, so its login is read on the provider that ran its newest request, which `account_provider` names. [books] and
 *  [ports] are read at CALL time, the SessionsWiring rule. */
internal class SessionAccountLabels(
    private val books: LiveBooks,
    private val ports: AccountPorts,
) : SessionAccountOf {
    override fun forRecords(records: List<SessionRecord>): SessionAccountOf {
        val served = records.mapNotNull { record ->
            val id = record.sessionId ?: return@mapNotNull null
            servedBy(record)?.let { id to it }
        }.toMap()
        // a record with no head and no provider that served it names no login
        val byKey = records.mapNotNull { record ->
            val id = record.sessionId ?: return@mapNotNull null
            (record.head ?: served[id]?.key)?.let { it to id }
        }.groupBy({ it.first }, { it.second }).mapValues { (_, ids) -> ids.distinct() }
        val live = books.all()
        val saved = byKey.mapNotNull { (key, sessions) ->
            val book = live[key]?.takeIf { it.authKind == CLIENT_AUTH_KIND } ?: return@mapNotNull null
            val source = book.sources.perfRows as? PerfRowsFileSource ?: return@mapNotNull null
            val ids = sessions.filterNot { ports.claudeLogins?.hasCarryingProof(key, it) == true }.toSet()
            if (ids.isEmpty()) return@mapNotNull null
            key to source.sessionAccounts(ids)
        }.toMap()
        return ListingViews(saved, byKey, served)
    }

    /** The provider a door session's login is read on; null for every other session, which names its head. */
    private fun servedBy(record: SessionRecord): LiveBook? =
        record.sessionId?.takeIf { record.route is SessionRoute.Door }?.let(books::servedBy)

    /** [record] as its logins are looked up: a door session on the provider [served] it. */
    private fun placed(record: SessionRecord, served: LiveBook?): SessionRecord =
        served?.let { record.copy(route = SessionRoute.Head(it.key)) } ?: record

    override fun write(record: SessionRecord, target: JsonObjectBuilder) {
        val served = servedBy(record)
        super.write(placed(record, served), target)
        served?.let { target.put("account_provider", it.provider) }
    }

    override fun label(head: String?, sessionId: String): String? = head?.let {
        val pool = books.all()[it]?.takeUnless { book -> book.authKind == CLIENT_AUTH_KIND }?.accounts
        account(it, sessionId, null, pool?.view(sessionId)?.selectedLabel, HashMap())
    }

    override fun pin(head: String?, sessionId: String): String? = pinOf(head, sessionId)

    override fun headPin(head: String?): String? = headPinOf(head)

    override fun switchOf(head: String?, sessionId: String): SessionAccountSwitch? = lastSwitch(head, sessionId)

    /** The labels as [forRecords] read them, with the accounts the perf rows saved for the sessions in view. One
     *  listing reads each head's pool once for all its sessions ([ids]), with each door session under the provider
     *  that served it as the listing began ([served]). A pool view re-reads every login's credentials: asked
     *  per row, 590 rows took /api/sessions to 23.5 s on a cold daemon, and one view per session still left 1.1 s of a
     *  1.6 s warm listing there. */
    private inner class ListingViews(
        private val saved: Map<String, PerfSessionAccountIndex.Snapshot>,
        private val ids: Map<String, List<String>>,
        private val served: Map<String, LiveBook>,
    ) : SessionAccountOf {
        override fun write(record: SessionRecord, target: JsonObjectBuilder) {
            val on = record.sessionId?.let(served::get)
            super.write(placed(record, on), target)
            on?.let { target.put("account_provider", it.provider) }
        }

        private val pools = HashMap<String, HeadAccountSessions?>()

        private fun poolOf(head: String?): HeadAccountSessions? = head?.let { key ->
            if (key !in pools) pools[key] = read(key)
            pools[key]
        }

        /** A pool that cannot read a listing at once (a test double) is asked per session, as before. */
        private fun read(head: String): HeadAccountSessions? {
            val pool = books.all()[head]?.accounts ?: return null
            val sessions = ids[head].orEmpty()
            return (pool as? HeadAccountSessionSource)?.sessions(sessions) ?: HeadAccountSessions(
                headPinnedLabel = pool.view(null).pinnedLabel,
                bySession = sessions.associateWith { id ->
                    pool.view(id).let { HeadAccountSessionChoice(it.selectedLabel, it.pinnedLabel, it.lastSwitch) }
                },
            )
        }

        private fun choiceOf(head: String?, session: String): HeadAccountSessionChoice? =
            poolOf(head)?.bySession?.get(session)

        /** Each saved account's name, read once for the listing: naming one decodes every Claude login on disk, and
         *  asked once a row that was most of the 32,000 reads behind one /api/sessions reply (Nov 12, 2026). */
        private val named = HashMap<String, String>()

        override fun label(head: String?, sessionId: String): String? =
            head?.let { account(it, sessionId, saved[it], choiceOf(it, sessionId)?.selectedLabel, named) }

        override fun pin(head: String?, sessionId: String): String? = choiceOf(head, sessionId)?.pinnedLabel

        override fun headPin(head: String?): String? = poolOf(head)?.headPinnedLabel

        override fun switchOf(head: String?, sessionId: String): SessionAccountSwitch? =
            choiceOf(head, sessionId)?.lastSwitch
                ?.let { SessionAccountSwitch(it.from, it.to, it.reason, it.atEpochMillis) }
    }

    /** The label this session is pinned to on its head's pool (its own pin, else the head's), or null. */
    private fun pinOf(head: String?, session: String): String? =
        head?.let { books.all()[it]?.accounts?.view(session)?.pinnedLabel }

    private fun headPinOf(head: String?): String? =
        head?.let { books.all()[it]?.accounts?.view(null)?.pinnedLabel }

    /** The session's own last switch on its head's pool (the pool's per-session record), or null. */
    private fun lastSwitch(head: String?, session: String): SessionAccountSwitch? =
        head?.let { books.all()[it]?.accounts?.view(session)?.lastSwitch }
            ?.let { SessionAccountSwitch(it.from, it.to, it.reason, it.atEpochMillis) }

    private fun account(
        head: String,
        session: String,
        saved: PerfSessionAccountIndex.Snapshot?,
        selected: String?,
        named: MutableMap<String, String>,
    ): String? {
        val book = books.all()[head] ?: return null
        return when {
            book.authKind == CLIENT_AUTH_KIND -> clientAccount(head, session, saved, named)
            book.accounts != null -> selected
            book.authKind?.let(AuthKindRegistry::isOAuth) == true -> SINGLE_LOGIN_LABEL
            else -> null
        }
    }

    /** [named] holds each saved account's name for whoever asks about many sessions at once; a head's key has no space
     *  in it, so the key cannot be read two ways. */
    private fun clientAccount(
        head: String,
        session: String,
        saved: PerfSessionAccountIndex.Snapshot?,
        named: MutableMap<String, String>,
    ): String? {
        val logins = ports.claudeLogins
        val live = logins?.carryingAccount(head, session)
        if (live != null || logins?.hasCarryingProof(head, session) == true) return live
        val account = saved?.accounts?.get(session) ?: return null
        return named.getOrPut("$head $account") { logins?.accountLabel(head, account) ?: account }
    }
}
