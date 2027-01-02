// NEW: each gateway this machine joined, as one more provider of its own gateway. The provider exists in memory alone:
// its address is the joined gateway's door, its key the file `splice join` keeps, read at each call, and its models the
// ones that gateway lists. splice.toml holds only `[join.<name>]`, and nothing that writes the file reads this.
package splice.share.server

import splice.core.topology.AuthConfig
import splice.core.topology.Dialect
import splice.core.topology.ProviderConfig
import splice.core.topology.Topology

public class JoinedProviders(private val logins: ServerLogins) {
    /** [declared] with a provider for each gateway it joins, after its own, so its own models come first. */
    public fun with(declared: Topology): Topology {
        if (declared.join.isEmpty()) return declared
        val joined = declared.join.mapValues { (name, join) ->
            val url = logins.origin(join.url) ?: join.url
            ProviderConfig(
                dialect = Dialect.ANTHROPIC_PASSTHROUGH,
                baseUrl = "$url/door",
                // why: an api-key provider reads <NAME>_API_KEY before its file, and a gateway joined as `openai` must
                // never be sent the key a person set for OpenAI. No shell can set a variable with a dot in its name.
                auth = AuthConfig(kind = "api-key", file = logins.keyFile(url)?.toString(), env = "join.$name"),
                joined = true,
            )
        }
        return declared.copy(providers = declared.providers + joined)
    }
}
