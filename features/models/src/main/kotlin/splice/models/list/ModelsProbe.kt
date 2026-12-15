// NEW: 2026-09-22 — ask ONE provider what it serves: resolve the list URL, present the credential
// that provider authenticates with, and hand the body to the pure parser.
//
// THE HEADERS ARE THE DIALECT'S, NOT A VENDOR'S. An anthropic-passthrough endpoint wants
// `x-api-key` and a version header; an openai-chat one wants a bearer. Both are sent where they
// apply rather than being switched on a provider KEY, because a per-vendor table is the hand-
// authored list this feature exists to retire. A vendor whose version header differs already
// declares it in `extra_headers`, and that declaration wins — the same precedence a turn uses.
//
// A REFUSAL NAMES WHICH REFUSAL IT IS. "The stored credential was rejected" and "splice held no
// credential to send" are different problems with different fixes, and a 401 alone cannot tell them
// apart — so whether a bearer was found is carried to the sentence rather than guessed at from it.
package splice.models.list

import splice.core.topology.AuthKind
import splice.core.topology.Dialect
import splice.core.topology.ProviderConfig
import splice.core.util.EnvReader
import splice.core.util.WallClock
import splice.core.wire.HttpStatus
import java.time.Instant

// Why a provider that forwards the caller's own Claude login is not asked, before the URL it would have asked.
private const val NONE_HELD = "this provider forwards your own Claude login, and no Claude account is added to " +
    "splice to ask with: "

// why: Anthropic's /v1/models answers 20 rows unless asked for more, so past 20 models the oldest fell off the list;
// 1000 is the largest page it serves (docs: "Defaults to 20. Ranges from 1 to 1000").
private const val ANTHROPIC_PAGE_LIMIT = 1_000

// A release date at the end of an Anthropic model ID (`-20251001`).
private val RELEASE_DATE = Regex("-\\d{8}$")

/** One provider's answer, with the URL that produced it so the operator can re-run it by hand. */
internal data class ProbedProvider(
    val key: String,
    val provider: ProviderConfig,
    val url: String,
    val roster: UpstreamRoster,
)

internal class ModelsProbe(
    private val http: ModelsHttp = JdkModelsHttp(),
    private val credentials: ModelCredentialSource,
    private val parser: UpstreamRosterParser = UpstreamRosterParser(),
    private val clock: WallClock = WallClock(System::currentTimeMillis),
) {

    fun probe(key: String, provider: ProviderConfig, env: EnvReader): ProbedProvider {
        val url = provider.rosterUrl
        val asked = paged(provider, url)
        if (provider.auth.kind == AuthKind.Client.wire) {
            // a Claude account added to the head is asked in the caller's place; the caller's own login never is
            val held = credentials.heldLogin(key) ?: return unpublished(key, provider, url, NONE_HELD + url)
            val answer = http(asked, headers(provider, null) + held)
            return ProbedProvider(key, provider, url, undated(provider, read(answer, url, provider, key, held = true)))
        }
        val bearer = credentials.bearer(provider, key, env)
        val answer = http(asked, headers(provider, bearer))
        return ProbedProvider(key, provider, url, undated(provider, read(answer, url, provider, key, bearer != null)))
    }

    /** An Anthropic list is asked for its largest page. A models_url that already names a limit keeps its own, and the
     *  roster's own URL stays the bare one, which is what the kept list is filed under. */
    private fun paged(provider: ProviderConfig, url: String): String = when {
        provider.dialect != Dialect.ANTHROPIC_PASSTHROUGH || "limit=" in url -> url
        '?' in url -> "$url&limit=$ANTHROPIC_PAGE_LIMIT"
        else -> "$url?limit=$ANTHROPIC_PAGE_LIMIT"
    }

    /** Anthropic lists a model under its dated snapshot ID (`claude-haiku-4-5-20251001`), which its undated ID names
     *  too. The undated ID joins the row's spellings, so a row splice.toml declares under it covers the listing and the
     *  picker shows that model once, not twice under one name. Every Anthropic-shaped list, whichever credential
     *  asked it. */
    private fun undated(provider: ProviderConfig, roster: UpstreamRoster): UpstreamRoster = when {
        provider.dialect != Dialect.ANTHROPIC_PASSTHROUGH -> roster
        roster is UpstreamRoster.Published -> UpstreamRoster.Published(
            roster.models.map { model ->
                val bare = model.id.replace(RELEASE_DATE, "")
                if (bare == model.id || bare in model.aliases) model else model.copy(aliases = model.aliases + bare)
            },
        )
        else -> roster
    }

    private fun unpublished(key: String, provider: ProviderConfig, url: String, why: String) =
        ProbedProvider(key, provider, url, UpstreamRoster.Unpublished(why))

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
                UpstreamRoster.Unpublished("nothing answers at $url; this local runtime is not running")
            } else {
                UpstreamRoster.Unreadable("nothing answers at $url")
            }
        // NOT routed through the local branch above: a URL that does not parse or a TLS failure is a
        // fault whether the endpoint is on this machine or not, and "not running" would send the
        // operator to restart a process that is already up.
        is ModelsAnswer.Failed -> UpstreamRoster.Unreadable("$url could not be asked: ${answer.detail}")
    }

    private fun served(
        answer: ModelsAnswer.Answered,
        url: String,
        provider: ProviderConfig,
        key: String,
        held: Boolean,
    ): UpstreamRoster = when {
        answer.status == HttpStatus.OK -> parser.parse(answer.body, url)
        answer.status != HttpStatus.UNAUTHORIZED && answer.status != HttpStatus.FORBIDDEN ->
            UpstreamRoster.Unreadable("HTTP ${answer.status} from $url")
        held -> UpstreamRoster.Unreadable(
            "$url refused the stored credential (HTTP ${answer.status}); ${fix(provider, key)}",
        )
        else -> UpstreamRoster.Unreadable(
            "$url wants a credential and splice holds none for '$key' (${provider.auth.kind}); ${fix(provider, key)}",
        )
    }

    /** The remedy for a refused stored credential. An OAuth token past its expiry is refreshed by the
     *  head on its first turn, so its refusal is not a login to redo; only a token that had not
     *  expired sends the operator to `splice login`. */
    private fun fix(provider: ProviderConfig, key: String): String {
        val expired = credentials.expiresAtMs(provider)?.takeIf { it <= clock() }
        return when {
            provider.auth.isApiKey -> "set ${provider.auth.effectiveApiKeyEnv(key)} with `splice key set`"
            provider.auth.kind == AuthKind.Client.wire ->
                "no Claude account added to splice for '$key' holds a token Anthropic accepts; a turn on one " +
                    "renews it, and one whose renewal fails needs signing in again on splice's accounts page"
            expired != null ->
                "the stored token expired at ${Instant.ofEpochMilli(expired)}; the head refreshes it on its " +
                    "first turn, with no login needed"
            else -> "run `splice login $key`"
        }
    }

    private fun headers(provider: ProviderConfig, bearer: String?): Map<String, String> =
        ModelList.headers(
            provider,
            buildMap {
                if (provider.dialect == Dialect.ANTHROPIC_PASSTHROUGH) bearer?.let { put("x-api-key", it) }
                bearer?.let { put("Authorization", "Bearer $it") }
            },
        )
}
