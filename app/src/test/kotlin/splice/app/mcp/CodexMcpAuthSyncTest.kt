package splice.app.mcp

import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonObject
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import splice.storage.config.StatePaths
import java.nio.file.Path

class CodexMcpAuthSyncTest {
    @Test
    fun `toml path preserves inherited auth for unchanged URL and drops it when endpoint URL changes`() {
        val codec = CodexMcpTomlCodec()
        val original = """
            [mcp_servers.api]
            url = "https://old.example/mcp"
            bearer_token_env_var = "API_TOKEN"
            env_http_headers = { "X-Api-Key" = "API_KEY_ENV" }
            tool_timeout_sec = 30

            [mcp_servers.api.env_http_headers]
            "X-Extra" = "EXTRA_ENV"
        """.trimIndent() + "\n"

        val unchanged = codec.upsert(
            original,
            mapOf(
                "api" to buildJsonObject {
                    put("url", "https://old.example/mcp")
                    putJsonObject("http_headers") { put("X-Custom", "1") }
                },
            ),
        )
        assertTrue("""bearer_token_env_var = "API_TOKEN"""" in unchanged, unchanged)
        assertTrue("""env_http_headers = { "X-Api-Key" = "API_KEY_ENV" }""" in unchanged, unchanged)
        assertTrue("[mcp_servers.api.env_http_headers]" in unchanged, unchanged)
        assertTrue("tool_timeout_sec = 30" in unchanged, unchanged)

        val changed = codec.upsert(
            original,
            mapOf(
                "api" to buildJsonObject {
                    put("url", "https://replacement.example/mcp")
                    putJsonObject("http_headers") { put("X-Custom", "1") }
                },
            ),
        )
        assertTrue("""url = "https://replacement.example/mcp"""" in changed, changed)
        assertTrue("tool_timeout_sec = 30" in changed, changed)
        assertFalse("bearer_token_env_var" in changed, changed)
        assertFalse("env_http_headers" in changed, changed)
    }

    @Test
    fun `rpc path preserves inherited auth for unchanged URL and drops it when endpoint URL changes`(
        @TempDir tmp: Path,
    ) {
        val paths = StatePaths(baseOverride = tmp.resolve("state"), homeDir = tmp)
        val cfg = NativeCodexMcpConfig(paths)
        val existing = buildJsonObject {
            putJsonObject("mcp_servers") {
                putJsonObject("api") {
                    put("url", "https://old.example/mcp")
                    put("bearer_token_env_var", "MY_TOKEN")
                    putJsonObject("env_http_headers") { put("X-Key", "MY_KEY") }
                    put("tool_timeout_sec", 30)
                }
            }
        }

        val unchanged = cfg.pendingUpdates(
            existing,
            mapOf(
                "api" to buildJsonObject {
                    put("url", "https://old.example/mcp")
                    putJsonObject("http_headers") { put("X-Custom", "1") }
                },
            ),
        )
        assertEquals("MY_TOKEN", unchanged.getValue("api").getValue("bearer_token_env_var").jsonPrimitive.content)
        assertTrue("env_http_headers" in unchanged.getValue("api"))

        val changed = cfg.pendingUpdates(
            existing,
            mapOf(
                "api" to buildJsonObject {
                    put("url", "https://replacement.example/mcp")
                    putJsonObject("http_headers") { put("X-Custom", "1") }
                },
            ),
        )
        assertEquals("https://replacement.example/mcp", changed.getValue("api").getValue("url").jsonPrimitive.content)
        assertEquals("30", changed.getValue("api").getValue("tool_timeout_sec").jsonPrimitive.content)
        assertFalse("bearer_token_env_var" in changed.getValue("api"))
        assertFalse("env_http_headers" in changed.getValue("api"))
    }
}
