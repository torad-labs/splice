package splice.diagnostics.doctor

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import splice.daemonclient.HeadTrace
import splice.daemonclient.TraceConfigProbe
import splice.storage.config.StatePaths
import splice.topology.TopologyLoader
import java.nio.file.Path

class DoctorTraceRuntimeTest {
    @Test
    fun `running config parser refuses absent or nonboolean trace instead of guessing off`() {
        val probe = TraceConfigProbe()
        assertEquals(
            HeadTrace(true),
            probe.parse("""{"effective":{"trace":true}}"""),
        )
        assertEquals(
            HeadTrace(false),
            probe.parse("""{"effective":{"trace":false}}"""),
        )
        assertNull(probe.parse("""{"effective":{}}"""))
        assertNull(probe.parse("""{"effective":{"trace":"false"}}"""))
    }

    @Test
    fun `declared on but running off names no current writes and a pending restart`(@TempDir tmp: Path) {
        val row = rows(tmp, "true", running = false).single()
        assertEquals(CheckStatus.WARN, row.status)
        assertTrue(row.detail.contains("will write after the next restart"), row.detail)
        assertTrue(row.detail.contains("nothing is written now"), row.detail)
        assertFalse(row.detail.contains("writes its FULL"), row.detail)
        assertTrue(row.notes.pendingRestart)
    }

    @Test
    fun `explicit off but running on still warns and labels next-start retention`(@TempDir tmp: Path) {
        val row = rows(tmp, "false", running = true).single()
        assertEquals("trace:local", row.name)
        assertTrue(row.detail.contains("still writes until the next restart"), row.detail)
        assertTrue(row.detail.contains("kept 7 day(s) on the next start"), row.detail)
        assertTrue(row.notes.pendingRestart)
        assertEquals(emptyList<String>(), rows(tmp, null, running = true).map { it.name })
    }

    @Test
    fun `both running and declared on need no doctor warning`(@TempDir tmp: Path) {
        assertEquals(emptyList<String>(), rows(tmp, "true", running = true).map { it.name })
    }

    @Test
    fun `unanswered daemon reports only an explicit opt-out as the next start`(@TempDir tmp: Path) {
        val row = rows(tmp, "false", running = null).single()
        assertTrue(row.detail.contains("next start"), row.detail)
        assertFalse(row.notes.pendingRestart)
        assertEquals(emptyList<String>(), rows(tmp, null, running = null).map { it.name })
    }

    @Test
    fun `invalid trace override is never echoed beyond true or false`(@TempDir tmp: Path) {
        val row = rows(tmp, "SENSITIVE_TEST_SECRET", running = false).single()
        assertEquals(CheckStatus.FAIL, row.status)
        assertTrue(row.detail.contains("neither true nor false"), row.detail)
        assertFalse(row.detail.contains("SENSITIVE_TEST_SECRET"), row.detail)
        assertFalse(row.notes.pendingRestart)
    }

    private fun rows(tmp: Path, declared: String?, running: Boolean?) = DoctorTraceChecks(
        StatePaths(baseOverride = tmp.resolve("state")),
    ).traceChecks(
        TopologyLoader.parse(
            """
            [providers.local]
            dialect = "openai-chat"
            base_url = "http://127.0.0.1:9/v1"
            auth = { kind = "api-key", env = "SYNTHETIC_KEY" }
            [[providers.local.models]]
            id = "m"
            context_window = 200000
            [heads.local]
            provider = "local"
            port = 3102
            discovery_prefix = "claude-local--"
            pinned_model = "m"
            ${if (declared == null) "" else "[heads.local.overrides]\ntrace = \"$declared\"\ntraceRetentionDays = \"7\""}
            """.trimIndent(),
        ),
        running?.let { mapOf("local" to HeadTrace(it)) },
    )

    /** Nothing is pending: the head inherits its provider's setting, and a restart changes nothing. */
    @Test
    fun `a head whose provider turned tracing off is off by choice, not waiting for a restart`(@TempDir tmp: Path) {
        val row = shared(tmp, head = "", running = false).single()
        assertEquals("trace:local", row.name)
        assertTrue(row.detail.contains("local does not write its request and reply trace"), row.detail)
        assertTrue(row.detail.contains("[providers.box] sets overrides.trace"), row.detail)
        assertTrue(row.fix.orEmpty().contains("from [providers.box]"), row.fix)
        assertFalse(row.notes.pendingRestart)
    }

    @Test
    fun `a head's own trace setting wins over its provider's`(@TempDir tmp: Path) {
        val own = "[heads.local.overrides]\ntrace = \"true\""
        assertEquals(emptyList<String>(), shared(tmp, own, running = true).map { it.name })
        assertTrue(shared(tmp, own, running = false).single().notes.pendingRestart)
    }

    @Test
    fun `a provider no head runs says its tracing is off`(@TempDir tmp: Path) {
        val row = checks(tmp, box("false"), running = null).single()
        assertEquals("trace:box", row.name)
        assertEquals(CheckStatus.WARN, row.status)
        assertTrue(row.fix.orEmpty().contains("from [providers.box]"), row.fix)
        assertEquals(emptyList<String>(), checks(tmp, box("true"), running = null).map { it.name })
        assertEquals(CheckStatus.FAIL, checks(tmp, box("maybe"), running = null).single().status)
    }

    /** Head `local` on provider `box`, which turned tracing off for everything it serves. */
    private fun shared(tmp: Path, head: String, running: Boolean) = checks(
        tmp,
        box("false") + "\n" + """
            [heads.local]
            provider = "box"
            port = 3102
            discovery_prefix = "claude-local--"
            pinned_model = "m"
        """.trimIndent() + "\n" + head,
        running,
    )

    private fun box(trace: String): String = """
        [providers.box]
        dialect = "openai-chat"
        base_url = "http://127.0.0.1:9/v1"
        auth = { kind = "api-key", env = "SYNTHETIC_KEY" }
        models = [{ id = "m", context_window = 200000 }]
        [providers.box.overrides]
        trace = "$trace"
    """.trimIndent()

    private fun checks(tmp: Path, toml: String, running: Boolean?) =
        DoctorTraceChecks(StatePaths(baseOverride = tmp.resolve("state")))
            .traceChecks(TopologyLoader.parse(toml), running?.let { mapOf("local" to HeadTrace(it)) })
}
