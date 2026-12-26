package splice.diagnostics.probe

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Test
import splice.core.util.EnvReader
import splice.upstream.transport.LocalRuntimeTiming

class LocalRuntimeTimingTest {
    @Test
    fun `LocalRuntimeTiming preserves defaults when env vars are unset`() {
        val defaults = LocalRuntimeTiming(EnvReader { null })
        assertEquals(2L, defaults.connectTimeoutSeconds())
        assertEquals(5L, defaults.probeTimeoutSeconds())
        assertEquals(120L, defaults.liveTimeoutSeconds())
        assertEquals(5_000L, defaults.watchIntervalMs())
    }

    @Test
    fun `LocalRuntimeTiming honors valid bounded env overrides`() {
        val values = mapOf(
            "SPLICE_LOCAL_CONNECT_TIMEOUT_S" to "10",
            "SPLICE_LOCAL_PROBE_TIMEOUT_S" to "15",
            "SPLICE_LOCAL_LIVE_TIMEOUT_S" to "240",
            "SPLICE_LOCAL_WATCH_INTERVAL_MS" to "15000",
        )
        val overridden = LocalRuntimeTiming(EnvReader(values::get))
        assertEquals(10L, overridden.connectTimeoutSeconds())
        assertEquals(15L, overridden.probeTimeoutSeconds())
        assertEquals(240L, overridden.liveTimeoutSeconds())
        assertEquals(15_000L, overridden.watchIntervalMs())
    }

    @Test
    fun `LocalRuntimeTiming falls back to defaults for out-of-range env values`() {
        val bad = mapOf(
            "SPLICE_LOCAL_CONNECT_TIMEOUT_S" to "0",
            "SPLICE_LOCAL_PROBE_TIMEOUT_S" to "9999",
            "SPLICE_LOCAL_WATCH_INTERVAL_MS" to "50",
        )
        val outOfRange = LocalRuntimeTiming(EnvReader(bad::get))
        assertEquals(2L, outOfRange.connectTimeoutSeconds())
        assertEquals(5L, outOfRange.probeTimeoutSeconds())
        assertEquals(5_000L, outOfRange.watchIntervalMs())
    }
}
