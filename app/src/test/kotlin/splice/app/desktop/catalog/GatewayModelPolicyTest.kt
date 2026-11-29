package splice.app.desktop.catalog

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.attribute.PosixFilePermissions

internal class GatewayModelPolicyTest {
    @TempDir
    lateinit var tmp: Path

    @Test
    fun `default policy serves latest model per family for unconfigured providers`() {
        val policy = GatewayModelPolicy()
        val candidates = listOf("claude-opus-5-5", "claude-opus-4-6", "claude-sonnet-5-5")
        assertEquals(ModelServeMode.LATEST, policy.forProvider("claude").mode)
        assertEquals(setOf("claude-opus-5-5", "claude-sonnet-5-5"), policy.servedIds("claude", candidates))
    }

    @Test
    fun `all mode serves every model, custom filters exact IDs, and latest restores default`() {
        val candidates = listOf("gpt-6.2", "gpt-6.1", "gpt-6.2-codex", "gpt-5.3-codex")
        val allPolicy = GatewayModelPolicy().withProvider("codex", ProviderModelPolicy(ModelServeMode.ALL))
        assertEquals(candidates.toSet(), allPolicy.servedIds("codex", candidates))

        val customPolicy = allPolicy.withProvider(
            "codex",
            ProviderModelPolicy(ModelServeMode.CUSTOM, listOf("gpt-6.1", "gpt-6.2-codex")),
        )
        assertEquals(setOf("gpt-6.1", "gpt-6.2-codex"), customPolicy.servedIds("codex", candidates))

        val resetPolicy = customPolicy.withProvider("codex", ProviderModelPolicy(ModelServeMode.LATEST))
        assertTrue(resetPolicy.providers.isEmpty(), "resetting to LATEST clears the provider override")
        assertEquals(setOf("gpt-6.2", "gpt-6.2-codex"), resetPolicy.servedIds("codex", candidates))
    }

    @Test
    fun `policy store persists owner-only JSON and reloads across instances`() {
        val stateDir = Files.createDirectories(tmp.resolve("state"))
        val store = GatewayModelPolicyStore(stateDir) {}
        assertTrue(store.get().providers.isEmpty(), "absent file starts with default LATEST policy")

        store.update { current ->
            current
                .withProvider("claude", ProviderModelPolicy(ModelServeMode.ALL))
                .withProvider("codex", ProviderModelPolicy(ModelServeMode.CUSTOM, listOf("gpt-6.2")))
        }
        val file = stateDir.resolve(GATEWAY_MODELS_FILE)
        assertTrue(Files.isRegularFile(file))
        assertEquals("rw-------", PosixFilePermissions.toString(Files.getPosixFilePermissions(file)))

        val reloaded = GatewayModelPolicyStore(stateDir) {}.get()
        assertEquals(ModelServeMode.ALL, reloaded.forProvider("claude").mode)
        assertEquals(ModelServeMode.CUSTOM, reloaded.forProvider("codex").mode)
        assertEquals(listOf("gpt-6.2"), reloaded.forProvider("codex").enabledIds)
        assertEquals(ModelServeMode.LATEST, reloaded.forProvider("grok").mode)
        assertFalse("grok" in reloaded.providers)
    }
}
