package splice.topology

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertInstanceOf
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import splice.core.topology.ApiKeyResponsesProfile
import java.nio.file.Path

class ResponsesProfileFindingsTest {
    @TempDir lateinit var dir: Path

    private fun provider(key: String, auth: String, dialect: String = "openai-responses") = """
        [providers.$key]
        dialect = "$dialect"
        base_url = "https://example.invalid/v1"
        auth = { kind = "$auth" }
        models = [{ id = "chat", context_window = 131072 }]
        quirks = { responses_profile = "openai", cache_key = "session-id" }
    """.trimIndent()

    @Test
    fun `check-config names every ignored profile at the provider even without a command`() {
        val source = listOf(
            provider("team", "chatgpt-oauth"),
            provider("trial", "grok-oauth"),
            provider("muse", "muse-oauth"),
            provider("chat", "api-key", "openai-chat"),
            provider("custom", "api-key"),
        ).joinToString("\n")
        val result = ConfigFindings.read(source, dir)
        val findings = assertInstanceOf(ConfigRead.Refused::class.java, result, result.toString()).findings
        val profiles = findings.filter { it.path.endsWith(".responses_profile") }
        val expected = listOf("team", "trial", "muse", "chat").map { "providers.$it.quirks.responses_profile" }
        assertEquals(expected.sorted(), profiles.map { it.path }.sorted())
        profiles.forEach { finding ->
            assertTrue("openai-responses" in finding.message && "API key" in finding.message, finding.message)
        }
    }

    @Test
    fun `API key and command credentials can select a profile independently of session caching`() {
        val key = provider("custom", "api-key")
        val command = provider("command", "command")
            .replace("kind = \"command\"", "kind = \"command\", credential_command = \"example\"")
        val result = ConfigFindings.read("$key\n$command", dir)
        val ready = assertInstanceOf(ConfigRead.Ready::class.java, result, result.toString())
        for (name in listOf("custom", "command")) {
            val quirks = ready.topology.providers.getValue(name).quirks
            assertEquals(ApiKeyResponsesProfile.OPENAI, quirks.responsesProfile)
            assertEquals("session-id", quirks.cacheKey)
        }
    }

    @Test
    fun `non-pool gateway provider with non-positive context_window reports only context_window`() {
        val source = """
            [providers.custom]
            dialect = "openai-responses"
            base_url = "https://example.invalid/v1"
            auth = { kind = "api-key" }
            context_window = 0
            models = [{ id = "chat", context_window = 131072 }]
        """.trimIndent()
        val result = ConfigFindings.read(source, dir)
        val findings = assertInstanceOf(ConfigRead.Refused::class.java, result, result.toString()).findings
        assertEquals(listOf("providers.custom.context_window"), findings.map { it.path })
    }
}
