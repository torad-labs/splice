// NEW: 2026-09-22 — ask ONE provider what it serves: resolve the list URL, present the credential
// that provider authenticates with, and hand the body to the pure parser.
//
// THE HEADERS ARE THE DIALECT'S, NOT A VENDOR'S. An anthropic-passthrough endpoint wants
// `x-api-key` and a version header; an openai-chat one wants a bearer. Both are sent where they
// apply rather than being switched on a provider KEY, because a per-vendor table is the hand-
// authored list this feature exists to retire. A vendor whose version header differs already
// declares it in `extra_headers`, and that declaration wins — the same precedence a turn uses.
// The rule lives in core (ModelListHeaders, 2026-12-15), so `splice add` asks a list with the same headers.
//
// A REFUSAL NAMES WHICH REFUSAL IT IS. "The stored credential was rejected" and "splice held no
// credential to send" are different problems with different fixes, and a 401 alone cannot tell them
// apart — so whether a bearer was found is carried to the sentence rather than guessed at from it.
package splice.models.list

import splice.core.topology.AuthKind
import splice.core.topology.ProviderConfig
import splice.core.topology.catalog.ModelListHeaders
import splice.core.util.EnvReader
import splice.core.util.WallClock
import splice.core.wire.HttpStatus
import splice.models.list.RosterMiss.CREDENTIAL
import splice.models.list.RosterMiss.ENDPOINT
import splice.models.list.RosterMiss.NOT_ASKED
import splice.models.list.RosterMiss.NOT_A_LIST
import java.time.Instant

// Why a provider that forwards the caller's own Claude login is not asked, before the URL it would have asked.
private const val NONE_HELD = "this provider forwards your own Claude login, and neither that login nor a Claude " +
    "account added to splice is available to ask with: "

/** One provider's answer, with the URL that produced it so the operator can re-run it by hand, and the one-way
 *  request key ([cacheKey]) so keys sending the exact same request share one kept list on disk. */
internal data class ProbedProvider(
    val key: String,
    val provider: ProviderConfig,
    val url: String,
    val roster: UpstreamRoster,
    val cacheKey: String? = null,
)

internal class ModelsProbe(
    private val http: ModelsHttp = JdkModelsHttp(),
    private val credentials: ModelCredentialSource,
    private val parser: UpstreamRosterParser = UpstreamRosterParser(),
    private val clock: WallClock = WallClock(System::currentTimeMillis),
) {

    /** [round] answers a request another ask of the round already sent (AskRound); alone, every request is sent. */
    fun probe(key: String, provider: ProviderConfig, env: EnvReader, round: AskRound = AskRound()): ProbedProvider {
        val url = provider.rosterUrl
        val asked = paged(provider, url)
        if (provider.auth.kind == AuthKind.Client.wire) {
            val (roster, cacheKey) = held(key, provider, url, asked, round)
            return ProbedProvider(key, provider, url, roster, cacheKey)
        }
        val bearer = credentials.bearer(provider, key, env)
        val sent = headers(provider, bearer)
        val answer = round.answer(asked, sent, http)
        val roster = read(answer, url, provider, key, bearer != null)
        return ProbedProvider(key, provider, url, roster, RosterRequestKey.of(asked, sent, provider.dialect))
    }

    /** The request cache key(s) [probe] would send for [key] and [provider], in the order it tries them. */
    fun cacheKeys(key: String, provider: ProviderConfig, env: EnvReader): List<String> {
        val asked = paged(provider, provider.rosterUrl)
        if (provider.auth.kind == AuthKind.Client.wire) {
            return credentials.heldLogins(key).map { login ->
                RosterRequestKey.of(asked, ModelListHeaders.holding(provider, login.headers), provider.dialect)
            }
        }
        val sent = headers(provider, credentials.bearer(provider, key, env))
        return listOf(RosterRequestKey.of(asked, sent, provider.dialect))
    }

    /** An Anthropic list is asked for its largest page, by the rule `splice add` asks by too (Dialect.listPage). The
     *  roster's own URL stays the bare one, which is what the kept list is filed under. */
    private fun paged(provider: ProviderConfig, url: String): String = provider.dialect.listPage(url)

    /** A Claude account added to the head is asked in the caller's place; the caller's own login never is. The
     *  accounts are asked in the order [credentials] gives them, and one the endpoint refuses (a token revoked, or its
     *  account removed, before its expiry) passes the ask to the next: one refused account held the head on its kept
     *  list until that token expired while another held one Anthropic accepts. Only a refusal passes it on; any other
     *  answer is the endpoint's own, and the next account would be given the same. Each account's request is one ask of
     *  [round], so a gateway provider asked with the same accounts shares its answers. */
    private fun held(
        key: String,
        provider: ProviderConfig,
        url: String,
        asked: String,
        round: AskRound,
    ): Pair<UpstreamRoster, String?> {
        val logins = credentials.heldLogins(key)
        if (logins.isEmpty()) return UpstreamRoster.Unpublished(NONE_HELD + url, CREDENTIAL) to null
        val refusals = mutableListOf<Int>()
        for (login in logins) {
            val sent = ModelListHeaders.holding(provider, login.headers)
            val answer = round.answer(asked, sent, http)
            if (answer !is ModelsAnswer.Answered || !refuses(answer.status)) {
                val roster = read(answer, url, provider, key, held = true)
                return roster to RosterRequestKey.of(asked, sent, provider.dialect)
            }
            login.refused()
            refusals += answer.status
        }
        return UpstreamRoster.Unreadable(refusedEvery(url, key, refusals), CREDENTIAL) to null
    }

    /** The line when every added account it was asked with is refused: how many it was asked with, since an expired
     *  account is not asked while another is held, and what renews one. */
    private fun refusedEvery(url: String, key: String, statuses: List<Int>): String {
        val accounts = if (statuses.size == 1) "the Claude account" else "the ${statuses.size} Claude accounts"
        return "$url refused $accounts added to splice for '$key' that it was asked with " +
            "(HTTP ${statuses.distinct().joinToString(", ")}); a turn on one renews its token, and one whose " +
            "renewal fails needs signing in again on splice's accounts page"
    }

    private fun refuses(status: Int): Boolean = status == HttpStatus.UNAUTHORIZED || status == HttpStatus.FORBIDDEN

    private fun read(
        answer: ModelsAnswer,
        url: String,
        provider: ProviderConfig,
        key: String,
        held: Boolean,
    ): UpstreamRoster = when (answer) {
        is ModelsAnswer.Answered -> served(answer, url, provider, key, held)
        // A local runtime that is not running is not a configuration fault — it is a process the
        // operator starts when they want it, and failing the verb over it would make `splice models`
        // red on any box where one of three local packs is up.
        is ModelsAnswer.NotListening ->
            if (provider.isLocal) {
                UpstreamRoster.Unpublished("nothing answers at $url; this local runtime is not running", ENDPOINT)
            } else {
                UpstreamRoster.Unreadable("nothing answers at $url", ENDPOINT)
            }
        // NOT routed through the local branch above: a URL that does not parse or a TLS failure is a
        // fault whether the endpoint is on this machine or not, and "not running" would send the
        // operator to restart a process that is already up.
        is ModelsAnswer.Failed -> UpstreamRoster.Unreadable(
            "$url could not be asked: ${answer.detail}",
            if (answer.sent) ENDPOINT else NOT_ASKED,
        )
    }

    private fun served(
        answer: ModelsAnswer.Answered,
        url: String,
        provider: ProviderConfig,
        key: String,
        held: Boolean,
    ): UpstreamRoster = when {
        answer.status == HttpStatus.OK -> parser.parse(answer.body, url, provider.dialect)
        !refuses(answer.status) ->
            UpstreamRoster.Unreadable("HTTP ${answer.status} from $url", statusMiss(answer.status))
        held -> UpstreamRoster.Unreadable(
            "$url refused the stored credential (HTTP ${answer.status}); ${fix(provider, key)}",
            CREDENTIAL,
        )
        else -> UpstreamRoster.Unreadable(
            "$url wants a credential and splice holds none for '$key' (${provider.auth.kind}); ${fix(provider, key)}",
            CREDENTIAL,
        )
    }

    /** A status that says the endpoint cannot answer now (failing, overloaded, rate-limited) is one asking again can
     *  get past; any other is the answer it gives every time it is asked. */
    private fun statusMiss(status: Int): RosterMiss = when {
        status == HttpStatus.TOO_MANY_REQUESTS || status >= HttpStatus.INTERNAL_SERVER_ERROR -> ENDPOINT
        else -> NOT_A_LIST
    }

    /** The remedy for a refused stored credential. An OAuth token past its expiry is refreshed by the
     *  head on its first turn, so its refusal is not a login to redo; only a token that had not
     *  expired sends the operator to `splice login`. */
    private fun fix(provider: ProviderConfig, key: String): String {
        val expired = credentials.expiresAtMs(provider)?.takeIf { it <= clock() }
        return when {
            provider.auth.isApiKey -> "set ${provider.auth.effectiveApiKeyEnv(key)} with `splice key set`"
            expired != null ->
                "the stored token expired at ${Instant.ofEpochMilli(expired)}; the head refreshes it on its " +
                    "first turn, with no login needed"
            else -> "run `splice login $key`"
        }
    }

    private fun headers(provider: ProviderConfig, bearer: String?): Map<String, String> =
        ModelListHeaders.presenting(provider, bearer)
}
