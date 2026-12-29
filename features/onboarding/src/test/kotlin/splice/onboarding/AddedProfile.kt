// A profile's provider as `splice add` writes it, read back the way a daemon reads it.
package splice.onboarding

import org.junit.jupiter.api.Assertions.assertTrue
import splice.core.topology.gateway.GatewayProviderRoute
import splice.topology.TopologyLoader
import java.nio.file.Files
import java.nio.file.Path

internal val daemonBlock = """
    [daemon]
    control_port = 3096
""".trimIndent() + "\n"

/** The profile [name] writes a provider that loads and that a catalog can be built from, where the rules on repeated
 *  model ids and unknown slots live; loading the file alone does not reach them. It names no model: a cloud profile's
 *  are discovered. */
internal fun assertProfileLoads(name: String, dir: Path) {
    val profile = requireNotNull(AddProfiles().find(name)) { "$name profile missing" }
    val path = dir.resolve("splice.toml")
    Files.writeString(path, daemonBlock + AddProfiles().toml(profile, name))
    val topology = TopologyLoader.loadOrMaterialize(path)
    assertTrue(topology.heads.isEmpty(), "splice add writes no head")
    val provider = requireNotNull(topology.providers[name]) { "$name provider absent" }
    assertTrue(provider.models.isEmpty(), "cloud profiles discover models live instead of hardcoding rows")
    val catalog = provider.catalogFor(GatewayProviderRoute(name, provider).selection)
    assertTrue(catalog.models.isEmpty(), "no hardcoded models before live discovery runs")
}
