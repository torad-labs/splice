// NEW: 2026-12-15 — the headers a provider's model list is asked with, moved here from features/models' ModelList and
// ModelsProbe so `splice add`'s models check (features/configuration, which may not depend on the models feature)
// sends what discovery sends. It sent a bare bearer, which an Anthropic endpoint refuses: Anthropic reads the key from
// `x-api-key` and wants an `anthropic-version` on every request.
package splice.core.topology.catalog

import splice.core.topology.Dialect
import splice.core.topology.ProviderConfig
import splice.core.wire.ANTHROPIC_VERSION_HEADER
import java.util.TreeMap

/** The headers a model list is asked with. Names compare case-insensitively, so a provider's `Anthropic-Version`
 *  replaces the default instead of riding beside it. */
public object ModelListHeaders {
    /** What a list [provider] publishes is asked with when splice presents [credential] for it: the dialect's
     *  defaults, the credential where the dialect carries it (`x-api-key` and a bearer on an Anthropic list, a bearer
     *  elsewhere), then the provider's own extra_headers, which win as they do on a turn. */
    public fun presenting(provider: ProviderConfig, credential: String?): Map<String, String> =
        defaults(provider.dialect).apply {
            if (provider.dialect == Dialect.ANTHROPIC_PASSTHROUGH) credential?.let { put("x-api-key", it) }
            credential?.let { put("Authorization", "Bearer $it") }
            putAll(provider.staticHeaders)
        }

    /** What a list [provider] publishes is asked with when splice asks it with an account it holds for a head that
     *  forwards the caller's own login: the dialect's defaults and the provider's extra_headers, then [login]'s own
     *  headers (its bearer, and the beta flag that admits an OAuth token), which carry the credential. */
    public fun holding(provider: ProviderConfig, login: Map<String, String>): Map<String, String> =
        defaults(provider.dialect).apply {
            putAll(provider.staticHeaders)
            putAll(login)
        }

    /** A pool member's list: the pool has already composed its turn headers, the credential included, so only the
     *  dialect's list defaults are filled in under [carried]. */
    public fun filling(dialect: Dialect, carried: Map<String, String>): Map<String, String> =
        defaults(dialect).apply { putAll(carried) }

    private fun defaults(dialect: Dialect): MutableMap<String, String> =
        TreeMap<String, String>(String.CASE_INSENSITIVE_ORDER).apply {
            put("Accept", "application/json")
            if (dialect == Dialect.ANTHROPIC_PASSTHROUGH) put(ANTHROPIC_VERSION_HEADER, ANTHROPIC_VERSION_DEFAULT)
        }
}

// why: the Anthropic API version a list is asked under when the provider names none in extra_headers. Moved with the
// headers from features/models' ModelList.
private const val ANTHROPIC_VERSION_DEFAULT = "2023-06-01"
