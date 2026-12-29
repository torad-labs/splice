// The providers of several heads of one splice.toml, each built the way the daemon builds it.
package splice.app.provider

import splice.core.topology.Topology
import splice.core.turn.WatchdogBudget
import splice.storage.config.ConfigService
import splice.upstream.Provider
import kotlin.time.Duration.Companion.seconds

internal fun ProviderAssembly.providersOf(
    heads: Set<String>,
    topology: Topology,
    config: ConfigService,
): Map<String, Provider> = heads.associateWith { key ->
    val head = topology.heads.getValue(key)
    val provider = topology.providers.getValue(head.provider)
    buildProvider(
        ProviderBuild(
            key = key,
            head = head,
            providerCfg = provider,
            catalog = provider.catalogFor(head),
            faultPlan = UpstreamFaultPlan(
                watchdog = WatchdogBudget(30.seconds, 30.seconds, 60.seconds),
                loginCommand = "$key login",
            ),
            cfg = config.getConfig(key),
        ),
    ).provider
}
