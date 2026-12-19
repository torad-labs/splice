// NEW: gateway-no-heads. A provider's own overrides are a layer of their own: the gateway reads them for the provider,
// a head on that provider reads them beneath its own, and the bounds a turn on the provider is held to (the daemon-wide
// timing knobs) are accepted there although a head's own overrides still refuse them. What the person sees is the
// effective config each reader gets, and the reason a refused line is given.
package splice.storage.config
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import splice.core.config.Knob
import splice.core.config.KnobSource
import java.nio.file.Path

class ProviderOverrideLayerTest {
    @TempDir
    lateinit var tmp: Path

    private val provider = "providers.pebble"

    private fun service(
        own: Map<String, Map<String, String>>,
        inherited: Map<String, Map<String, String>> = emptyMap(),
    ) = ConfigService(
        StatePaths(baseOverride = tmp.resolve("state")),
        perHeadOverrides = own,
        envReader = { null },
        inheritedOverrides = inherited,
    )

    @Test
    fun `the chosen alias follows the snapshot even when both aliases hold the same value`() {
        val env = mutableMapOf("CLAUDEX_REASONING_EFFORT" to "low", "CODEX_REASONING_EFFORT" to "low")
        val config = ConfigService(StatePaths(baseOverride = tmp.resolve("state")), envReader = { env[it] })
        val before = config.getConfig()
        env.remove("CLAUDEX_REASONING_EFFORT")
        val after = before.current()

        assertEquals("CLAUDEX_REASONING_EFFORT", before.environmentName(Knob.EFFORT))
        assertEquals("CODEX_REASONING_EFFORT", after.environmentName(Knob.EFFORT))
        assertEquals("low", after.effort)
        val changed = config.patch(mapOf("effort" to "high")).effective
        assertEquals(KnobSource.RUNTIME, changed.source(Knob.EFFORT))
        assertEquals(null, changed.environmentName(Knob.EFFORT))
        assertEquals("low", before.effort)
    }

    @Test
    fun `a provider's serving bound reaches the gateway's read and the heads on the provider`() {
        val bounds = mapOf("upstreamTimeoutMs" to "600000", "firstByteTimeoutMs" to "45000")
        val config = service(own = mapOf(provider to bounds, "peb" to emptyMap()), inherited = mapOf("peb" to bounds))

        assertEquals(600_000L, config.getConfig(provider).upstreamTimeoutMs)
        assertEquals(45_000L, config.getConfig(provider).firstByteTimeoutMs)
        assertEquals(600_000L, config.getConfig("peb").upstreamTimeoutMs, "a head reads its provider's bound")
        assertTrue(config.coerceRejects().isEmpty(), config.coerceRejects().toString())
    }

    @Test
    fun `a headless provider can opt out of capture and set retention without changing other routes`() {
        val local = mapOf("trace" to "false", "traceRetentionDays" to "2")
        val config = service(own = mapOf(provider to local))

        assertTrue(config.coerceRejects().isEmpty(), config.coerceRejects().toString())
        val direct = config.getConfig(provider)
        assertFalse(direct.trace)
        assertEquals(2, direct.traceRetentionDays)
        assertEquals(KnobSource.PROVIDER, direct.source(Knob.TRACE))
        assertTrue(config.getConfig().trace)
        assertTrue(config.getConfig("providers.other").trace)
        assertEquals(KnobSource.DEFAULT, config.getConfig().source(Knob.TRACE_RETENTION_DAYS))
    }

    @Test
    fun `provider trace defaults reach commands but wire and Code Mode controls stay local`() {
        val shared = mapOf(
            "maxInflight" to "4",
            "trace" to "false",
            "traceRetentionDays" to "2",
            "traceMaxBodyChars" to "1024",
            "wireTap" to "2",
            "codeModeUnifiedImageBudget" to "true",
        )
        val config = service(
            own = mapOf(provider to shared, "peb" to mapOf("trace" to "false")),
            inherited = mapOf("peb" to shared, "second" to shared),
        )

        assertEquals(4, config.getConfig(provider).maxInflight)
        assertEquals(4, config.getConfig("peb").maxInflight)
        assertEquals(4, config.getConfig("second").maxInflight)
        assertFalse(config.getConfig("peb").trace)
        assertFalse(config.getConfig("second").trace)
        assertEquals(2, config.getConfig("second").traceRetentionDays)
        assertFalse(config.getConfig(provider).trace)
        assertEquals(2, config.getConfig(provider).traceKeptDays)
        assertEquals(1024, config.getConfig(provider).traceMaxBodyChars)
        assertEquals(2, config.getConfig(provider).wireTap)
        assertTrue(config.getConfig(provider).codeModeUnifiedImageBudget)
        assertEquals(0, config.getConfig("peb").wireTap)
        assertFalse(config.getConfig("second").codeModeUnifiedImageBudget)
        assertEquals(1024, config.getConfig("second").traceMaxBodyChars)
        assertTrue(config.coerceRejects().isEmpty(), config.coerceRejects().toString())
    }

    @Test
    fun `a head's own serving bound is still refused, and the provider's bound under it still holds`() {
        val config = service(
            own = mapOf(
                provider to mapOf("upstreamTimeoutMs" to "600000"),
                "peb" to mapOf("upstreamTimeoutMs" to "5"),
            ),
            inherited = mapOf("peb" to mapOf("upstreamTimeoutMs" to "600000")),
        )

        assertEquals(600_000L, config.getConfig("peb").upstreamTimeoutMs)
        val why = config.coerceRejects()["heads.peb.upstreamTimeoutMs"]
        assertEquals("is daemon-wide; set it under [defaults] instead", why)
    }

    @Test
    fun `a daemon-wide knob that is not a serving bound is refused on a provider, at the provider's own path`() {
        val layer = mapOf("ingressReadIdleMs" to "5000", "upstreamTimeoutMs" to "600000")
        val config = service(own = mapOf(provider to layer))

        val rejects = config.coerceRejects()
        assertTrue("providers.pebble.overrides.ingressReadIdleMs" in rejects, rejects.toString())
        assertFalse("providers.pebble.overrides.upstreamTimeoutMs" in rejects, rejects.toString())
    }
}
