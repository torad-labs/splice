package splice.codemode.bridge.state.repository

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.nio.file.Path

internal class CodeModeSqliteTwoJvmTest : CodeModeSqliteTestSupport() {
    @Test
    fun `two JVMs overlapping handover fence writes by owner generation and held conversation`(@TempDir tmp: Path) {
        val loc = location(tmp.resolve("code-mode"))
        val recordA = richSnapshot("a", updatedAt = 2_000L)
        val recordB = richSnapshot("b", updatedAt = 2_000L)
        val repo1 = repository(loc)
        try {
            assertEquals(CodeModeRepositoryWrite.Committed(1L), repo1.save("a", 0L, listOf(recordA), emptyList()))
            assertEquals(CodeModeRepositoryWrite.Committed(1L), repo1.save("b", 0L, listOf(recordB), emptyList()))
            assertEquals(setOf("a"), repo1.retire(setOf("a")))

            val child = runProbe("handover", loc.dir.toString(), loc.legacyFile.toString(), "a", "b")
            assertTrue("generation=2" in child, child)
            assertTrue("held=NotOwner" in child, child)
            assertTrue("other=Committed(2)" in child, child)

            assertEquals(
                CodeModeRepositoryWrite.NotOwner("b", 1L),
                repo1.save("b", 1L, listOf(recordB.copy(output = "parent-after")), emptyList()),
            )
            assertEquals(
                CodeModeRepositoryWrite.Committed(2L),
                repo1.save("a", 1L, listOf(recordA.copy(output = "parent-held")), emptyList()),
            )
            repo1.releaseHold("a")

            val adopted = runProbe("adopt", loc.dir.toString(), loc.legacyFile.toString(), "a")
            assertTrue("adopt=2" in adopted, adopted)
            assertTrue("save=Committed(3)" in adopted, adopted)
            assertEquals(
                CodeModeRepositoryWrite.NotOwner("a", 1L),
                repo1.save("a", 2L, listOf(recordA.copy(output = "stale-parent")), emptyList()),
            )
        } finally {
            repo1.close()
        }
    }

    @Test
    fun `a killed JVM's uncommitted WAL frame leaves the committed state recoverable`(@TempDir tmp: Path) {
        val loc = location(tmp.resolve("code-mode"))
        val record = richSnapshot("conv-crash", updatedAt = 3_000L)
        repository(loc).use { repo -> repo.save("conv-crash", 0L, listOf(record), emptyList()) }

        val child = runProbe("crash", loc.dir.toString())
        assertTrue("uncommitted-written" in child, child)

        repository(loc).use { recovered ->
            assertEquals(listOf(record), recovered.load().records)
            val integrity = recovered.integrityCheck()
            assertTrue(integrity.ok, integrity.detail)
        }
    }

    private fun runProbe(vararg args: String): String {
        val java = Path.of(System.getProperty("java.home"), "bin", "java").toString()
        val classpath = System.getProperty("codex.testClasspath") ?: System.getProperty("java.class.path")
        val command = listOf(java, "-cp", classpath, "splice.codemode.bridge.state.repository.SqliteCodeProbe") + args
        val process = ProcessBuilder(command).redirectErrorStream(true).start()
        val output = process.inputStream.bufferedReader().use { it.readText() }
        val exit = process.waitFor()
        assertEquals(0, exit, output)
        return output
    }
}
