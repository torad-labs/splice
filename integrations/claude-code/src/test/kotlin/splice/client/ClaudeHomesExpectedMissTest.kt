package splice.client

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import splice.core.util.HandledFailures
import java.nio.file.Files
import java.nio.file.Path

class ClaudeHomesExpectedMissTest {
    @TempDir
    lateinit var tmp: Path

    @Test
    fun `missing worktrees and dangling links resolve to themselves without a handled failure`() {
        val missing = tmp.resolve("deleted-worktree")
        val dangling = tmp.resolve("dangling-link")
        Files.createSymbolicLink(dangling, missing)
        val before = HandledFailures.totalCount()
        val resolve = RealPathOrSelf()

        assertEquals(missing, resolve(missing))
        assertEquals(dangling, resolve(dangling))
        assertEquals(before, HandledFailures.totalCount())
    }

    @Test
    fun `an unexpected resolution failure is still recorded as a handled failure`() {
        val first = tmp.resolve("loop-a")
        val second = tmp.resolve("loop-b")
        Files.createSymbolicLink(first, second)
        Files.createSymbolicLink(second, first)
        val before = HandledFailures.totalCount()

        assertEquals(first, RealPathOrSelf()(first))
        assertEquals(before + 1, HandledFailures.totalCount())
        assertEquals("claude_homes.real_path", HandledFailures.recent().last().operation)
    }
}
