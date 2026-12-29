package splice.mcp.harness

import kotlinx.serialization.json.Json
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
    fun `native codex config preserves env auth and env_vars unless replaced`(@TempDir tmp: Path) {
        val paths = StatePaths(baseOverride = tmp.resolve("codex-cfg-state"), homeDir = tmp)
        val cfg = NativeCodexMcpConfig(paths)
        val existing = buildJsonObject {
            putJsonObject("mcp_servers") {
                putJsonObject("http-srv") {
                    put("url", "https://old.example/mcp")
                    put("bearer_token_env_var", "MY_TOKEN")
                    putJsonObject("env_http_headers") { put("X-Key", "MY_KEY") }
                    put("tool_timeout_sec", 30)
                }
                putJsonObject("stdio-srv") {
                    put("command", "old")
                    put("env_vars", Json.parseToJsonElement("""["KEEP_ME"]"""))
                }
            }
        }
        val kept = cfg.pendingUpdates(
            existing,
            mapOf(
                "http-srv" to buildJsonObject {
                    put("url", "https://old.example/mcp")
                    putJsonObject("http_headers") { put("X-Custom", "1") }
                },
                "stdio-srv" to buildJsonObject { put("command", "new") },
            ),
        )
        assertEquals("MY_TOKEN", kept.getValue("http-srv").getValue("bearer_token_env_var").jsonPrimitive.content)
        assertTrue("env_http_headers" in kept.getValue("http-srv"))
        assertTrue("env_vars" in kept.getValue("stdio-srv"))

        val replaced = cfg.pendingUpdates(
            existing,
            mapOf(
                "http-srv" to buildJsonObject {
                    put("url", "http://127.0.0.1:3096/mcp/http-srv")
                    putJsonObject("http_headers") { put("Authorization", "Bearer NEW") }
                },
                "stdio-srv" to buildJsonObject { put("url", "http://127.0.0.1:3096/mcp/stdio-srv") },
            ),
        )
        assertFalse("bearer_token_env_var" in replaced.getValue("http-srv"))
        assertFalse("env_http_headers" in replaced.getValue("http-srv"))
        assertFalse("env_vars" in replaced.getValue("stdio-srv"))
    }

    @Test
    fun `toml path preserves inherited auth for unchanged URL and drops it when endpoint URL changes`() {
        val codec = CodexMcpTomlCodec()
        val original = """
            [mcp_servers.api]
            url = "https://old.example/mcp"
            bearer_token_env_var = "API_TOKEN"
            env_http_headers = { "X-Api-Key" = "API_KEY_ENV" }
            tool_timeout_sec = 30

            [mcp_servers.tabled]
            url = "https://old.example/mcp"

            [mcp_servers.tabled.env_http_headers]
            "X-Extra" = "EXTRA_ENV"
        """.trimIndent() + "\n"
        val entryAt = { url: String ->
            buildJsonObject {
                put("url", url)
                putJsonObject("http_headers") { put("X-Custom", "1") }
            }
        }

        val old = entryAt("https://old.example/mcp")
        val unchanged = codec.upsert(original, mapOf("api" to old, "tabled" to old))
        assertTrue("""bearer_token_env_var = "API_TOKEN"""" in unchanged, unchanged)
        assertTrue("""env_http_headers = { "X-Api-Key" = "API_KEY_ENV" }""" in unchanged, unchanged)
        assertTrue("[mcp_servers.tabled.env_http_headers]" in unchanged, unchanged)
        assertTrue(""""X-Extra" = "EXTRA_ENV"""" in unchanged, unchanged)
        assertTrue("tool_timeout_sec = 30" in unchanged, unchanged)

        val replacement = entryAt("https://replacement.example/mcp")
        val changed = codec.upsert(original, mapOf("api" to replacement, "tabled" to replacement))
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

    @Test
    fun `codex toml codec preserves multiline restrictions, array tables, and non-transport subtables`() {
        val codec = CodexMcpTomlCodec()
        val original = """
            model = "gpt-5.4"

            [mcp_servers.ast-grep]
            command = "old-cmd"
            tool_timeout_sec = 45
            enabled_tools = [
              "find_code",
              "dump_syntax_tree",
            ]

            [mcp_servers.ast-grep.oauth]
            client_id = "keep-oauth"

            [[profiles]]
            name = "work"

            [mcp_servers.keep_me]
            url = "https://keep.example/mcp"
        """.trimIndent() + "\n"

        val updated = codec.upsert(
            original,
            mapOf(
                "ast-grep" to buildJsonObject {
                    put("url", "http://127.0.0.1:3096/mcp/ast-grep")
                    putJsonObject("http_headers") {
                        put("Authorization", "Bearer TOKEN")
                        put("X-Splice-Head", "codex")
                    }
                },
            ),
        )
        assertTrue("""model = "gpt-5.4"""" in updated, updated)
        assertTrue("[mcp_servers.keep_me]" in updated, updated)
        assertTrue("[mcp_servers.ast-grep.oauth]" in updated, updated)
        assertTrue("[[profiles]]" in updated, updated)
        assertTrue("tool_timeout_sec = 45" in updated, updated)
        assertTrue(
            """
            enabled_tools = [
              "find_code",
              "dump_syntax_tree",
            ]
            """.trimIndent() in updated,
            updated,
        )
        assertTrue("""url = "http://127.0.0.1:3096/mcp/ast-grep"""" in updated, updated)
        assertFalse("old-cmd" in updated, updated)
    }

    @Test
    fun `codex toml codec handles dotted transport keys, quoted bracketed headers, nested arrays, and env auth`() {
        val codec = CodexMcpTomlCodec()
        val original = """
            [mcp_servers.api]
            url = "https://old.example/mcp"
            http_headers.Authorization = "Bearer old"
            bearer_token_env_var = "API_TOKEN"
            env_http_headers = { "X-Api-Key" = "API_KEY_ENV" }
            matrix = [
              ["a", "b"],
            ]

            [mcp_servers.tabled]
            url = "https://old.example/mcp"

            [mcp_servers.tabled.env_http_headers]
            "X-Extra" = "EXTRA_ENV"

            [projects."/home/user/[work]"]
            trust_level = "trusted"
        """.trimIndent() + "\n"

        val kept = buildJsonObject {
            put("url", "https://old.example/mcp")
            putJsonObject("http_headers") { put("X-Custom", "1") }
        }
        val keptAuth = codec.upsert(original, mapOf("api" to kept, "tabled" to kept))
        assertTrue("""[projects."/home/user/[work]"]""" in keptAuth, keptAuth)
        assertTrue("""trust_level = "trusted"""" in keptAuth, keptAuth)
        assertTrue("""bearer_token_env_var = "API_TOKEN"""" in keptAuth, keptAuth)
        assertTrue("""env_http_headers = { "X-Api-Key" = "API_KEY_ENV" }""" in keptAuth, keptAuth)
        assertTrue("[mcp_servers.tabled.env_http_headers]" in keptAuth, keptAuth)
        assertFalse("http_headers.Authorization" in keptAuth, keptAuth)

        val hosted = buildJsonObject {
            put("url", "http://127.0.0.1:3096/mcp/api")
            putJsonObject("http_headers") { put("Authorization", "Bearer SPLICE") }
        }
        val replacedAuth = codec.upsert(original, mapOf("api" to hosted, "tabled" to hosted))
        assertTrue("""[projects."/home/user/[work]"]""" in replacedAuth, replacedAuth)
        assertFalse("bearer_token_env_var" in replacedAuth, replacedAuth)
        assertFalse("env_http_headers" in replacedAuth, replacedAuth)
    }
}
