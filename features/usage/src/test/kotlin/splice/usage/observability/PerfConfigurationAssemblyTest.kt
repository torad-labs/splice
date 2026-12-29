package splice.usage.observability

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNotEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import splice.core.util.EnvReader
import splice.storage.config.ConfigService
import splice.storage.config.StatePaths
import java.nio.file.Files
import java.nio.file.Path

class PerfConfigurationAssemblyTest {
    // GOOD TEST: it caught a real mistake (Nov 28 to Dec 28, 2026).
    @Test
    fun `per head gate and timing changes persist while next boot export settings do not relabel running owners`(
        @TempDir directory: Path,
    ) {
        val paths = StatePaths(baseOverride = directory)
        val config = ConfigService(paths, envReader = EnvReader { null })
        val history = PerfConfigHistory(paths.perfConfigurationFile)
        val tracking = PerfConfigTracking(config, setOf("a", "b"), "test-boot", history)
        try {
            tracking.start()
            val before = history.intervals(0, Long.MAX_VALUE).associate { it.head to it.revision }
            config.headLayer.set("a", mapOf("maxInflight" to "3"))
            tracking.drain()
            val after = history.intervals(
                0,
                Long.MAX_VALUE,
            ).filter { it.untilMs == null }.associate { it.head to it.revision }
            assertNotEquals(before["a"], after["a"])
            assertEquals(before["b"], after["b"])
            config.patch(mapOf("firstByteTimeoutMs" to 12345L))
            tracking.drain()
            val timed = history.intervals(
                0,
                Long.MAX_VALUE,
            ).filter { it.untilMs == null }.associate { it.head to it.revision }
            assertNotEquals(after["a"], timed["a"])
            config.patch(
                mapOf(
                    "telemetryPrometheusEnabled" to true,
                    "telemetryOtlpHeaders" to "{\"Authorization\":\"private\"}",
                ),
            )
            tracking.drain()
            assertEquals(
                timed,
                history.intervals(0, Long.MAX_VALUE).filter {
                    it.untilMs == null
                }.associate { it.head to it.revision },
            )
            history.persist(System.currentTimeMillis() + 1)
            val saved = Files.readString(paths.perfConfigurationFile)
            assertFalse("Authorization" in saved || "private" in saved, "no header reaches the file: $saved")
            PerfConfigHistory(paths.perfConfigurationFile).use { offline ->
                val intervals = offline.intervals(0, Long.MAX_VALUE)
                assertTrue(intervals.any { it.head == "a" && it.revision == before["a"] })
                assertEquals(timed["a"], intervals.last { it.head == "a" }.revision, "the last policy is kept too")
                assertTrue(intervals.all { it.untilMs != null && it.bootId == "test-boot" })
            }
        } finally {
            tracking.close()
        }
    }
}
