package splice.app.provider

import kotlinx.coroutines.test.runTest
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import splice.app.TokenUrlRefreshCall
import splice.core.auth.RefreshAttempt
import splice.storage.config.StatePaths
import java.nio.file.Path

class MuseLegacyDialectTest {
    @Test
    fun `legacy Muse topology boots on Responses and names the stale declaration once`(@TempDir root: Path) = runTest {
        val lines = mutableListOf<String>()
        val paths = StatePaths(baseOverride = root.resolve("state"))
        val provider = ProviderAssembly(
            statePaths = paths,
            probeScope = backgroundScope,
            log = { lines += it },
            refreshCall = TokenUrlRefreshCall { _, _ -> RefreshAttempt.Denied("synthetic") },
        )
        val wired = provider.buildProvider(museBuild(root, paths, "muse", "anthropic-passthrough"))
        assertEquals("https://api.meta.ai/v1/responses", wired.provider.upstreamUrl)
        assertEquals(1, lines.count { it.contains("stale") && it.contains("openai-responses") }, "$lines")
    }

    @Test
    fun `Muse Responses appends v1 only when its declared base lacks it`(@TempDir root: Path) = runTest {
        val paths = StatePaths(baseOverride = root.resolve("state"))
        val lines = mutableListOf<String>()
        val assembly = ProviderAssembly(
            statePaths = paths,
            probeScope = backgroundScope,
            log = { lines += it },
            refreshCall = TokenUrlRefreshCall { _, _ -> RefreshAttempt.Denied("synthetic") },
        )
        val oldBase = assembly.buildProvider(museBuild(root, paths, "muse", "openai-responses"))
        assertEquals("https://api.meta.ai/v1/responses", oldBase.provider.upstreamUrl)
        assertEquals(1, lines.count { it.contains("base_url") && it.contains("stale") }, "$lines")
        val currentBase = assembly.buildProvider(
            museBuild(root, paths, "muse", "openai-responses", "https://api.meta.ai/v1"),
        )
        assertEquals("https://api.meta.ai/v1/responses", currentBase.provider.upstreamUrl)
    }

    @Test
    fun `Muse OAuth on a different provider or unsupported dialect still refuses`(@TempDir root: Path) = runTest {
        val paths = StatePaths(baseOverride = root.resolve("state"))
        val assembly = ProviderAssembly(
            statePaths = paths,
            probeScope = backgroundScope,
            log = {},
            refreshCall = TokenUrlRefreshCall { _, _ -> RefreshAttempt.Denied("synthetic") },
        )
        for ((provider, dialect) in listOf("not-muse" to "anthropic-passthrough", "muse" to "openai-chat")) {
            val error = assertThrows(IllegalArgumentException::class.java) {
                assembly.buildProvider(museBuild(root, paths, provider, dialect))
            }
            assertTrue(error.message.orEmpty().contains("incompatible auth kind"), error.message)
        }
    }
}
