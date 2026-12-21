package splice.mods.events

import splice.core.topology.ProviderConfig
import splice.core.util.EnvReader
import splice.oauth.StoredCredential
import splice.storage.process.ProcessRunner
import splice.upstream.transport.HeaderRedaction

/** Read through the same credential sources as the provider, including keys added after daemon start. */
public class ModSecretSources(
    private val env: EnvReader,
    names: Set<String> = ProcessRunner().environmentNames(),
) {
    @Volatile public var providers: Map<String, ProviderConfig> = emptyMap()

    private val environmentNames = (names + setOf("ANTHROPIC_API_KEY", "ANTHROPIC_AUTH_TOKEN"))
        .filter { !it.startsWith("XDG_SESSION_") && (HeaderRedaction.isSecret(it) || "LOGIN" in it) }
    private val stored = StoredCredential()

    public fun read(): Set<String> = buildSet {
        environmentNames.mapNotNullTo(this, env::invoke)
        for ((key, provider) in providers) {
            val name = provider.auth.effectiveApiKeyEnv(key)
            env(name)?.let(::add)
            provider.staticHeaders.filterKeys(HeaderRedaction::isSecret).values.forEach(::add)
            stored.bearer(provider, key, env)?.let(::add)
        }
        removeIf(String::isBlank)
    }
}
