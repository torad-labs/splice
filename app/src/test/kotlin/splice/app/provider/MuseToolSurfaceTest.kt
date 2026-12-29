package splice.app.provider

import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import splice.app.TokenUrlRefreshCall
import splice.core.auth.RefreshAttempt
import splice.core.parse.AnthropicParse
import splice.storage.config.StatePaths
import java.nio.file.Path

class MuseToolSurfaceTest {
    @Test
    fun `Muse defers its large tool set by default and keeps the search server-side`(@TempDir root: Path) = runTest {
        val turn = turn(root, null)
        val tools = turn.requestBody.getValue("tools").jsonArray.map { it.jsonObject }
        assertEquals(12, tools.count { it["defer_loading"]?.jsonPrimitive?.content == "true" })
        assertEquals(1, tools.count { it["type"]?.jsonPrimitive?.content == "tool_search" })
        assertEquals("function", tools.first()["type"]?.jsonPrimitive?.content)
        assertNull(tools.last()["execution"], "Meta owns hosted search, not splice's client controller")
        assertNull(turn.toolSearch)
        // The eager side is the client's one non-MCP tool and the caller every Muse conversation lists from its first request.
        assertEquals(2, turn.meta.tools.eager)
        val caller = tools.single { it["name"]?.jsonPrimitive?.content == "CallToolByName" }
        assertNull(caller["defer_loading"], "the caller is listed outright, never behind the hosted search")
        assertEquals(12, turn.meta.tools.deferred)
    }

    @Test
    fun `an explicit disabled surface leaves every Muse tool eager`(@TempDir root: Path) = runTest {
        val turn = turn(root, "enabled = false")
        val tools = turn.requestBody.getValue("tools").jsonArray.map { it.jsonObject }
        assertEquals(14, tools.size, "the 13 client tools and the caller")
        assertTrue(tools.none { "defer_loading" in it || it["type"]?.jsonPrimitive?.content == "tool_search" })
        assertNull(turn.meta.tools.deferred)
    }

    @Test
    fun `an explicit surface table replaces Muse prefix defaults`(@TempDir root: Path) = runTest {
        val turn = turn(root, "defer_prefixes = [\"not-a-tool\"]")
        val tools = turn.requestBody.getValue("tools").jsonArray.map { it.jsonObject }
        assertEquals(14, tools.size, "the 13 client tools and the caller")
        assertTrue(tools.none { "defer_loading" in it || it["type"]?.jsonPrimitive?.content == "tool_search" })
        assertEquals(0, turn.meta.tools.deferred)
    }

    private suspend fun turn(root: Path, surface: String?): splice.upstream.BuiltTurn {
        val paths = StatePaths(baseOverride = root.resolve("state"))
        val assembly = ProviderAssembly(
            paths,
            kotlinx.coroutines.CoroutineScope(kotlinx.coroutines.Dispatchers.Unconfined),
            log = {},
            refreshCall = TokenUrlRefreshCall { _, _ -> RefreshAttempt.Denied("synthetic") },
        )
        val extra = surface?.let { "[providers.muse.quirks.tool_surface]\n$it" }.orEmpty()
        val ctx = museBuild(root, paths, baseUrl = "https://api.meta.ai/v1", model = "muse-spark-1.3", extra = extra)
        val tools = (0 until 12).joinToString(",") { index ->
            """{"name":"mcp__synthetic_$index","description":"Synthetic","input_schema":{"type":"object"}}"""
        }
        val body = AnthropicParse.parseAnthropicBody(
            """{"model":"muse-spark-1.3","messages":[{"role":"user","content":"synthetic"}],
            "tools":[{"name":"splice_exec","input_schema":{"type":"object"}},$tools]}""",
        )
        return assembly.buildProvider(ctx).provider.buildTurn(body, compact = false, sessionId = "synthetic-session")
    }
}
