// DR-167: DoctorCommandTest's only derived-env fixture names the head AND the provider `openrouter`,
// so a doctor that derives <KEY>_API_KEY from the PROVIDER key reads identically to one deriving
// from the HEAD key — the conflation is invisible (mutating headAuthOf(key, …) to
// headAuthOf(provider, …) left every arm green). This class separates the two for good: head `fast`
// on provider `openrouter`, no auth.env, only FAST_API_KEY supplied. The daemon wires the derived
// default from the head key (effectiveApiKeyEnv), so the only honest variable is FAST_API_KEY.
package splice.diagnostics.doctor

import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import splice.core.testing.TestPorts
import java.nio.file.Path

class DoctorHeadKeyTest {

    // Head key `fast` ≠ provider key `openrouter`; the api-key provider omits `env`, so auth resolves
    // through the derived <KEY>_API_KEY default — and only the HEAD-derived FAST_API_KEY is supplied.
    private val starterTomlHeadNotProvider = """
        [daemon]
        control_port = 4499

        [providers.openrouter]
        dialect = "openai-chat"
        base_url = "https://openrouter.example/api/v1"
        auth = { kind = "api-key" }

        [[providers.openrouter.models]]
        id = "m"
        context_window = 200000

        [heads.fast]
        provider = "openrouter"
        port = 4501
        discovery_prefix = "claude-fast--"
        pinned_model = "m"

        [heads.fast.claude]
        command = "claude-fast"
    """.trimIndent()

    // OPENROUTER_API_KEY is deliberately absent, so a provider-keyed headAuthOf reports this healthy
    // head as unauthed (FAIL) and names the wrong variable.
    @Test
    fun `the derived KEY_API_KEY comes from the head key, never the provider key`(@TempDir tmp: Path) {
        val install = DoctorInstall(tmp, starterTomlHeadNotProvider, TestPorts.reserve()).linked("claude-fast")

        val (ok, out) = DoctorTestPorts.run(install.env(mapOf("FAST_API_KEY" to "k")))
        assertTrue(ok, "expected the head-derived FAST_API_KEY to satisfy auth:\n$out")
        assertTrue(out.contains("FAST_API_KEY is set"), out)
        assertFalse(out.contains("OPENROUTER_API_KEY"), out)
    }
}
