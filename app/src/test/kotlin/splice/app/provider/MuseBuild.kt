// A Muse command read from splice.toml, as the daemon hands it to the provider assembly.
package splice.app.provider

import splice.core.turn.WatchdogBudget
import splice.storage.config.ConfigService
import splice.storage.config.StatePaths
import splice.topology.TopologyLoader
import java.nio.file.Path
import kotlin.time.Duration.Companion.seconds

/** [extra] is TOML written after the head's table. */
internal fun museBuild(
    root: Path,
    paths: StatePaths,
    provider: String = "muse",
    dialect: String = "openai-responses",
    baseUrl: String = "https://api.meta.ai",
    model: String = "muse-spark-1.3[1m]",
    extra: String = "",
): ProviderBuild {
    val topology = TopologyLoader.parse(
        """
        [providers.$provider]
        dialect = "$dialect"
        base_url = "$baseUrl"
        auth = { kind = "muse-oauth", file = "${root.resolve("auth.json")}" }
        [[providers.$provider.models]]
        id = "$model"
        context_window = 1000000
        [heads.claude-muse]
        provider = "$provider"
        port = 31393
        discovery_prefix = "claude-muse--"
        pinned_model = "$model"
        $extra
        """.trimIndent(),
    )
    val head = topology.heads.getValue("claude-muse")
    val cfg = topology.providers.getValue(provider)
    return ProviderBuild(
        key = "claude-muse",
        head = head,
        providerCfg = cfg,
        catalog = cfg.catalogFor(head),
        faultPlan = UpstreamFaultPlan(
            watchdog = WatchdogBudget(60.seconds, 60.seconds, 600.seconds),
            loginCommand = "claude-muse login",
        ),
        cfg = ConfigService(paths).getConfig("claude-muse"),
    )
}
