package splice.client.mcp

// NEW: v0.4.0 FEATURES.md §8 — MCP-only authority and deliberate revocation on management-key rotation.
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNotEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import splice.core.util.HandledFailures
import java.nio.file.Files
import java.nio.file.Path
import java.util.concurrent.Callable
import java.util.concurrent.Executors

class McpAccessKeyTest {
    @Test
    fun `scoped capability is stable and never accepts the management key`() {
        val key = McpAccessKey { "synthetic-management-secret" }
        val scoped = key()
        assertNotEquals("synthetic-management-secret", scoped)
        assertEquals(scoped, key())
        assertTrue(key.matchesBearer("Bearer $scoped"))
        assertFalse(key.matchesBearer("Bearer synthetic-management-secret"))
        assertFalse(key.matchesBearer(null))
        assertFalse(key.matchesBearer("Bearer ${scoped.dropLast(1)}x"))
    }

    // The derivation is pinned to a vector computed outside the JVM (Python hmac, 2026-09-23): the
    // key rides in generated MCP client configs, so a change in scope, encoding or hex case would
    // strand every configured client while every relative assertion above stayed green.
    @Test
    fun `the scoped capability is HMAC-SHA256 of the MCP scope under the management key`() {
        assertEquals(
            "185a66cb46afccec43484e34f38a7f1db9727aee3c1105ae17208d7adc36ca0c",
            McpAccessKey { "synthetic-management-secret" }(),
        )
    }

    @Test
    fun `management rotation explicitly revokes the old scoped capability`(@TempDir state: Path) {
        var management = "synthetic-old"
        val old = McpAccessKey(stateDir = state) { management }()
        management = "synthetic-new"
        // The daemon reads its management key once, so a replaced key meets the publication in the next process.
        val next = McpAccessKey(stateDir = state) { management }
        assertFalse(next.matchesBearer("Bearer $old"))
        assertTrue(next.matchesBearer("Bearer ${next()}"))

        // Rotations at once from one bearer: one of them replaces it, and the bearer it returns is the one in force.
        repeat(20) { round ->
            val expected = next()
            val pool = Executors.newFixedThreadPool(4)
            val rotated = pool.invokeAll(List(4) { Callable { runCatching { next.rotate(expected) } } })
                .mapNotNull { it.get().getOrNull() }
            pool.shutdown()
            assertEquals(listOf(next()), rotated, "round $round")
        }
    }

    @Test
    fun `a missing key or fence is normal, reports no failure and never restores a revoked key`(@TempDir state: Path) {
        HandledFailures.clearForTests()
        val key = { McpAccessKey(stateDir = state) { "synthetic-management-secret" } }
        val bootstrap = key()()
        val rotated = key().rotate(bootstrap)
        // Only the fence beside the management key is left: the state after mcp-hub was cleared.
        Files.list(state.resolve("mcp-hub")).use { files -> files.toList() }.forEach(Files::delete)

        val fresh = key()()

        assertNotEquals(bootstrap, fresh, "the revoked bootstrap key came back")
        assertNotEquals(rotated, fresh)
        val reported = HandledFailures.recent().map { it.operation }
        assertTrue(reported.none { it.startsWith("mcp_access_publication") }, "$reported")
    }
}
