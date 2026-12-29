// NEW (V4-109): the three ARCH-AUDIT config-honesty fixes, pinned where they live.
//
// Each cell is a claim the row had to make TRUE rather than merely assert, and each was RED before
// its fix — the mutation is named in the cell so the next reader can see the old code fail:
//   (1) usageWarnPct: 0 used to fall BACK to 80 (`if (warnPct > 0) warnPct else DEFAULT_WARN_PCT`),
//       so an operator asking for silence got warnings, and the shadowed constant it fell back to
//       was a second declaration of Knob.USAGE_WARN_PCT's own default.
//   (2) portCollisions(): the control plane was not a participant, so a head declaring the port the
//       daemon itself binds was reported clean and the two fought over the socket at start.
//   (3) coerceAll: an unknown key or an uncoercible value was DROPPED IN SILENCE — the knob kept
//       its default and nothing anywhere said the operator's line had not been read.
package splice.storage.config
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import splice.core.model.ModelEntry
import splice.core.topology.AuthConfig
import splice.core.topology.ClaudeWrapperConfig
import splice.core.topology.DaemonConfig
import splice.core.topology.Dialect
import splice.core.topology.HeadConfig
import splice.core.topology.ProviderConfig
import splice.core.topology.Topology
import java.nio.file.Path

class ConfigHonestyPinsTest {
    /** One head at [port]. With no `control_port` declared the daemon's own port is the knob
     *  default, which is the case the old check could not see. */
    private fun oneHeadOn(port: Int, controlPort: Int? = null) = Topology(
        daemon = DaemonConfig(controlPort = controlPort),
        providers = mapOf(
            "openrouter" to ProviderConfig(
                dialect = Dialect.OPENAI_CHAT,
                baseUrl = "https://openrouter.example/api/v1",
                auth = AuthConfig("api-key", env = "OPENROUTER_API_KEY"),
                models = listOf(ModelEntry("m", contextWindow = 200_000)),
            ),
        ),
        heads = mapOf(
            "a" to HeadConfig(
                provider = "openrouter",
                port = port,
                discoveryPrefix = "claude-openrouter--",
                pinnedModel = "m",
                claude = ClaudeWrapperConfig(command = "claude-a"),
            ),
        ),
    )

    @Test
    fun `portCollisions counts the control plane as a listener - V4-109`() {
        // MUTATION: drop the `controlPort to CONTROL_PLANE_OWNER` term and this returns empty.
        val topology = oneHeadOn(port = 3096)
        // The ORDER is pinned too: heads in declaration order, the control plane appended, because
        // the collision message renders this list and the operator reads it top to bottom.
        assertEquals(
            mapOf(3096 to listOf("a", "daemon.controlPort")),
            topology.portCollisions(),
            "a head on the daemon's own default control port is a collision the operator must see",
        )
    }

    @Test
    fun `a declared control port is the one folded in, and heads elsewhere stay clean - V4-109`() {
        val quiet = oneHeadOn(port = 3200)
        assertEquals(emptyMap<Int, List<String>>(), quiet.portCollisions())
        val declared = oneHeadOn(port = 3200, controlPort = 3200)
        assertEquals(mapOf(3200 to listOf("a", "daemon.controlPort")), declared.portCollisions())
        assertEquals(emptyMap<Int, List<String>>(), oneHeadOn(port = 3096, controlPort = 3200).portCollisions())
    }

    @Test
    fun `a bool knob's value that is not a bool word is refused by name, never read as off - V4-286`(
        @TempDir tmp: Path,
    ) {
        val logged = mutableListOf<String>()
        val service = ConfigService(
            statePaths = StatePaths(baseOverride = tmp.resolve("state")),
            perHeadOverrides = mapOf("typo" to mapOf("trace" to "enabled"), "off" to mapOf("trace" to "Off")),
            envReader = { name -> if (name == "CLAUDEX_DEBUG") "y" else null },
            log = { logged += it },
        )

        val rejects = service.coerceRejects()
        assertEquals("not a valid bool", rejects["heads.typo.trace"], "trace = 'enabled' was read as off: $rejects")
        assertFalse("heads.off.trace" in rejects, "off is a bool word: $rejects")
        assertFalse(service.getConfig("off").trace)
        repeat(3) { service.getConfig() }
        // Once, not once per read: the environment does not change, and every request reads the config.
        val said = logged.count { it.contains("ignoring invalid env value for debug: 'y'") }
        assertEquals(1, said, logged.joinToString())
        assertEquals(mapOf("progressLine" to "invalid value"), service.patch(mapOf("progressLine" to "2")).rejected)
    }
}
