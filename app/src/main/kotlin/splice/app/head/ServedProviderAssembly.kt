// NEW: gateway-no-heads. Every provider in splice.toml, assembled for the gateway from the provider's own config, with no
// head to hold it: its credential and books (the same books a head of the same identity has, BooksKeys), a runtime a
// gateway turn runs through, and the ServedProvider the gateway reads it by. A splice.toml with no [heads.*] serves
// every provider. A provider that cannot be built is left out with a line saying why; it never stops the daemon.
package splice.app.head

import splice.accounts.claude.CLAUDE_LOGIN_HEAD
import splice.app.control.GatewayRoutes
import splice.app.provider.HeadBuildInputs
import splice.app.provider.LiveRosterCatalog
import splice.app.provider.ProviderLogins
import splice.app.provider.ServedProvider
import splice.app.provider.ServedTarget
import splice.app.provider.ServingProviders
import splice.core.auth.ClientAuthProvider
import splice.core.config.PROVIDER_LAYER_PREFIX
import splice.core.topology.ProviderConfig
import splice.core.topology.Topology
import splice.core.topology.gateway.BooksKeys
import splice.core.topology.gateway.GatewayProviderRoute
import splice.core.topology.gateway.HeadFallbacks
import splice.core.util.Cancellables
import splice.core.util.LogSink
import splice.core.util.SafeFailureText
import splice.head.ProviderRuntime
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CopyOnWriteArrayList

internal class ServedProviderAssembly(
    private val topology: Topology,
    private val buildInputs: HeadBuildInputs,
    private val managedHeadFactory: ManagedHeadFactory,
    private val log: LogSink,
) : ServingProviders, GatewayRoutes {
    private val keys = BooksKeys(topology)
    private val logins = ProviderLogins()
    private val served = CopyOnWriteArrayList<ServedProvider>()
    private val runtimes = CopyOnWriteArrayList<ProviderRuntime>()
    private val unbuilt = ConcurrentHashMap<String, String>()

    /** Each provider as the gateway serves it: a 0.6.4 file's head still says what its provider does not (HeadFallbacks). */
    private val providers = HeadFallbacks(topology).providers()

    /** The model rosters the gateway needs beside the heads': one per provider, under the key its books are kept under, so
     *  a head of the same identity and the gateway read one roster and the endpoint is asked once. */
    fun rosterProviders(): Map<String, ProviderConfig> = providers.entries.associate { (provider, config) ->
        val key = keys.forProvider(provider)
        key to buildInputs.effectiveProvider(key, config, legacyKnobsGovern = false)
    }

    fun firstModels(): Set<String> = providers.mapNotNull { (key, provider) ->
        keys.forProvider(key).takeIf { selectionOf(key, provider).selectsFirstModel }
    }.toSet()

    /** Assembles and starts one runtime per provider. After the heads are assembled, since a head of the same identity
     *  builds the books first and the gateway's route is a second route over them. */
    fun open() {
        providers.forEach { (provider, config) ->
            Cancellables.runCatchingCancellable { serve(provider, config) }.onFailure { failure ->
                val why = SafeFailureText.render(failure)
                unbuilt[provider] = why
                log("[$provider] not served by the gateway: $why\n")
            }
        }
    }

    override fun invoke(): List<ServedProvider> = served.toList()

    override fun unbuilt(): Map<String, String> = unbuilt.toSortedMap()

    /** The direct routes join the heads in the daemon's drain and handover phases. */
    override fun running(): List<ProviderRuntime> = runtimes.toList()

    private fun selectionOf(key: String, config: ProviderConfig) =
        GatewayProviderRoute(key, config, publishedOnly = key in topology.server.upstreams).assembly

    private fun serve(provider: String, config: ProviderConfig) {
        val key = keys.forProvider(provider)
        // the provider's own overrides, apart from every head key: the gateway reads no head block
        val layer = "$PROVIDER_LAYER_PREFIX$provider"
        val ctx = buildInputs.providerContext(
            key,
            selectionOf(provider, config),
            config,
            legacyKnobsGovern = false,
            configKey = layer,
        )
        val live = LiveRosterCatalog(ctx).attached()
        val route = managedHeadFactory.assembleRoute(live, layer)
        route.runtime.open()
        runtimes += route.runtime
        val managed = managedHeadFactory.managed(live, route.wired, route.books, route.runtime.head, launchSpec = null)
        val forwardsLogin = route.wired.auth is ClientAuthProvider
        val target = ServedTarget(managed, layer, command = CLAUDE_LOGIN_HEAD.takeIf { forwardsLogin })
        served += ServedProviderRoute(provider, live, route, logins, target)
    }
}
