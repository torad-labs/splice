package splice.storage.mcp
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import splice.core.mcp.McpHarness
import splice.core.mcp.McpImportSource
import splice.core.mcp.McpRegistryNames
import splice.storage.config.StatePaths
import java.io.IOException
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.attribute.PosixFilePermissions

class McpUserRegistryTest {
    @TempDir
    lateinit var tmp: Path

    @Test
    fun `missing or malformed registry reads as empty`() {
        val paths = StatePaths(baseOverride = tmp.resolve("state"), homeDir = tmp)
        val registry = McpUserRegistry(paths)
        assertTrue(registry.read().servers.isEmpty())
        assertTrue(registry.read().harnesses.isEmpty())

        Files.createDirectories(registry.file.parent)
        Files.writeString(registry.file, "{not-valid-json")
        assertTrue(registry.read().servers.isEmpty())

        val rec = McpRegistryRecord(
            name = "new-srv",
            entry = buildJsonObject { put("command", "node") },
            source = McpImportSource.AGY,
        )
        assertThrows(IOException::class.java) { registry.merge(listOf(rec)) }
        assertThrows(IOException::class.java) { registry.rememberHarnesses(setOf(McpHarness.AGY)) }
        assertEquals("{not-valid-json", Files.readString(registry.file))

        val newer = """{"version":2,"servers":{}}"""
        Files.writeString(registry.file, newer)
        assertThrows(IOException::class.java) { registry.merge(listOf(rec)) }
        assertEquals(newer, Files.readString(registry.file))

        // A link whose target is gone is a registry that can't be read, not a missing one.
        Files.delete(registry.file)
        Files.createSymbolicLink(registry.file, tmp.resolve("elsewhere.json"))
        assertThrows(IOException::class.java) { registry.merge(listOf(rec)) }
        assertTrue(Files.isSymbolicLink(registry.file))
    }

    @Test
    fun `merge persists owner-only registry and writes backup on overwrite`() {
        val paths = StatePaths(baseOverride = tmp.resolve("state"), homeDir = tmp)
        val registry = McpUserRegistry(paths)
        val first = McpRegistryRecord(
            name = "dev-notes",
            entry = buildJsonObject {
                put("type", "http")
                put("url", "https://mcp.example.invalid/mcp")
            },
            source = McpImportSource.CLAUDE_CODE,
            importedAt = "2026-11-22T00:00:00Z",
        )
        registry.merge(listOf(first), setOf(McpHarness.CLAUDE, McpHarness.AGY))
        assertTrue(Files.isRegularFile(registry.file))
        if ("posix" in registry.file.fileSystem.supportedFileAttributeViews()) {
            assertEquals("rw-------", PosixFilePermissions.toString(Files.getPosixFilePermissions(registry.file)))
        }

        val second = McpRegistryRecord(
            name = "ast-grep",
            entry = buildJsonObject { put("command", "uvx") },
            source = McpImportSource.CODEX,
        )
        val previous = Files.readString(registry.file)
        val updated = registry.merge(listOf(second), setOf(McpHarness.CODEX))
        assertEquals(updated, McpUserRegistry(paths).read(), "what merge returns is what the file holds")
        assertEquals(setOf("dev-notes", "ast-grep"), updated.servers.keys)
        assertEquals(setOf(McpHarness.CLAUDE, McpHarness.AGY, McpHarness.CODEX), updated.harnesses)

        val backups = paths.stateDir.resolve("mcp-registry-backups")
        assertTrue(Files.isDirectory(backups))
        val backup = Files.list(backups).use { it.toList() }.single()
        assertEquals(previous, Files.readString(backup))

        // What this version can't read stays in the file through a change.
        val odd = """{"version":1,"servers":{"odd":{"note":"no entry"}},"harnesses":["agy","tomorrow"]}"""
        Files.writeString(registry.file, odd)
        registry.merge(listOf(second))
        val kept = Files.readString(registry.file)
        assertTrue("no entry" in kept && "tomorrow" in kept && "uvx" in kept, kept)

        // Two holders adding different servers at once lose neither.
        val adding = (1..8).map { n ->
            Thread { McpUserRegistry(paths).merge(listOf(second.copy(name = "added-$n"))) }.apply { start() }
        }
        adding.forEach(Thread::join)
        val names = registry.read().servers.keys
        assertEquals((1..8).map { "added-$it" }.toSet(), names.filter { it.startsWith("added-") }.toSet())
    }

    @Test
    fun `redactUrl strips userinfo, query strings and fragments while preserving host and path`() {
        val names = McpRegistryNames()
        assertEquals(
            "https://mcp.exa.ai/mcp",
            names.redactUrl("https://mcp.exa.ai/mcp?exaApiKey=secret-token#frag"),
        )
        assertEquals(
            "https://mcp.example.invalid:8443/mcp",
            names.redactUrl("https://user:pass@mcp.example.invalid:8443/mcp?token=abc#h"),
        )
        assertEquals("https://mcp.example.invalid/mcp", names.redactUrl("https://mcp.example.invalid/mcp"))
        assertNull(names.redactUrl(null))
        assertEquals(McpHarness.AGY, names.harness("antigravity"))
        assertEquals(McpImportSource.CODEX, names.source("codex"))
    }
}
