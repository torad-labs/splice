// MOVED: 2026-10-27 from ModelRosters.kt, unchanged — where a head's model list is asked, and the credential the ask
// presents. Beside StoredModelCredentials, which it asks through; ModelRosters (app.provider) keeps each list.
package splice.auth

import splice.auth.claude.AddedLoginHeaders
import splice.core.auth.CredentialKey
import splice.core.auth.Credentials
import splice.core.model.DiscoveredRoster
import splice.core.topology.AuthKind
import splice.core.topology.ProviderConfig
import splice.core.util.DaemonLog
import splice.core.util.EnvReader
import splice.core.util.LogSink
import splice.models.discovery.Discovery
import splice.models.discovery.ModelDiscovery
import splice.models.list.AskRound
import splice.oauth.StoredCredential

/** Where a head's roster comes from: its endpoint and credential, or a live publication that owns membership. */
public fun interface HeadModelsSource {
    public fun discover(key: String, provider: ProviderConfig): Discovery

    /** [discover] as one ask of [round]: heads and gateway providers that send one endpoint the same request in a round
     *  share its answer (AskRound). A source with no endpoint of its own (a test's fake) asks alone. */
    public fun discover(key: String, provider: ProviderConfig, round: AskRound): Discovery = discover(key, provider)

    /** The credential [discover] presents for [key], as a one-way key that is never logged; null when it presents
     *  none. A head that forwards the caller's own login presents which added account it is asked with instead
     *  (EndpointModels). A source that presents nothing (a test's fake) is never asked again for a changed
     *  credential. */
    public fun presenting(key: String, provider: ProviderConfig): String? = null

    /** The one-way key [key]'s kept list is filed under, so keys asking one endpoint as one account share one kept list
     *  on disk; a renewed token keeps the same key. Empty for a test fake that sends no HTTP request, which falls back
     *  to per-key storage. */
    public fun cacheKeys(key: String, provider: ProviderConfig): List<String> = emptyList()

    /** Null leaves the endpoint in charge. An authoritative empty roster still replaces any kept list. */
    public fun authoritativeRosterFor(key: String): DiscoveredRoster? = null
}

/** Production [HeadModelsSource]: the models feature's discovery, presenting the credential a head's turns present
 *  (StoredCredential.bearer, the same one `splice models` uses): an api-key head's key from the environment, its key
 *  file or the key store, in the head's own order, else the token a sign-in left in the head's credential file. Both
 *  read through one [StoredCredential], so a key store that cannot be read is said once per version however often it
 *  is reread. */
public class EndpointModels(
    private val env: EnvReader = EnvReader(System::getenv),
    log: LogSink = LogSink(DaemonLog::write),
    /** The Claude accounts added to each head: a head that forwards the caller's own login is asked with one. */
    private val added: AddedLoginHeaders? = null,
) : HeadModelsSource {
    private val stored = StoredCredential(log = log)
    private val discovery = ModelDiscovery(StoredModelCredentials(stored, added))

    override fun discover(key: String, provider: ProviderConfig): Discovery = discovery.discover(key, provider, env)

    override fun discover(key: String, provider: ProviderConfig, round: AskRound): Discovery =
        discovery.discover(key, provider, env, round)

    override fun cacheKeys(key: String, provider: ProviderConfig): List<String> =
        discovery.cacheKeys(key, provider, env)

    /** A head that forwards the caller's own login is asked with its added accounts, and its turns never run on them,
     *  so it presents which account is tried first and how its token stands (AddedLoginHeaders.watched), never the
     *  token: adding an account, the one tried first dying or refused, and a dead or refused one renewed or signed in
     *  again are changes the roster recheck asks again for, and the pool renewing a live token is none. */
    override fun presenting(key: String, provider: ProviderConfig): String? = when (provider.auth.kind) {
        AuthKind.Client.wire -> added?.watched(key)
        else -> stored.bearer(provider, key, env)?.let { CredentialKey.fromCredentials(Credentials.Bearer(it)) }
    }
}
