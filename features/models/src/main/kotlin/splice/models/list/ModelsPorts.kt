// NEW: model-listing inputs and output belong to the feature; app supplies disk, credentials, and stdout.
package splice.models.list

import splice.core.topology.ProviderConfig
import splice.core.util.EnvReader

/** The configured providers and the path named in command diagnostics. */
public data class ModelConfiguration(
    public val path: String,
    public val providers: Map<String, ProviderConfig>,
)

/** Loads the same provider configuration the daemon uses. */
public fun interface ModelConfigurationSource {
    public fun load(): ModelConfiguration
}

/** Reads a provider's credential without exposing its storage format to model discovery. */
public fun interface ModelCredentialSource {
    public fun bearer(provider: ProviderConfig, key: String, env: EnvReader): String?

    /** When the stored OAuth token this provider presents expires, in epoch milliseconds; null when
     *  there is none or it carries no expiry (an api-key). A refusal of an expired token is the head's
     *  refresh not yet run, never a login to redo, and the probe's sentence has to say which. */
    public fun expiresAtMs(provider: ProviderConfig): Long? = null

    /** For a provider that forwards the caller's own Claude login: the logins splice holds for head [key] instead,
     *  the Claude accounts added to it (Nov 17, 2026: the door lists and runs Claude's models on those accounts), in
     *  the order they are asked; empty when none is added. */
    public fun heldLogins(key: String): List<HeldLogin> = emptyList()
}

/** A login splice holds for a head that forwards the caller's own Claude login: one Claude account added to it. */
public interface HeldLogin {
    /** The headers that present it. */
    public val headers: Map<String, String>

    /** The endpoint refused it (HTTP 401 or 403) although it was offered as usable: revoked, or its account removed.
     *  Its source tries it after every other login until it holds another token. */
    public fun refused()
}
