// NEW (discipline L4): red/green proof of the discard wall.
package splice.firchecks

import org.jetbrains.kotlin.cli.common.ExitCode
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.nio.file.Path

class MustConsumeCheckerTest(@TempDir workDir: Path) {
    private val fixtures = FixtureCompiler("must-consume-fixtures", workDir)

    @Test
    fun `a discarded MustConsume value is a compile error`() {
        assertFixtureRed("red/DiscardedMustConsume.kt.txt", "DiscardedMustConsume.kt")
    }

    @Test
    fun `a statement-position if branch tail is a compile error`() {
        assertFixtureRed("red/StatementIfBranchTail.kt.txt", "StatementIfBranchTail.kt")
    }

    @Test
    fun `a statement-position when branch tail is a compile error`() {
        assertFixtureRed("red/StatementWhenBranchTail.kt.txt", "StatementWhenBranchTail.kt")
    }

    @Test
    fun `a non-tail discard inside a consumed branch is a compile error`() {
        assertFixtureRed("red/MidBranchDiscard.kt.txt", "MidBranchDiscard.kt")
    }

    @Test
    fun `a bare safe-call statement discard is a compile error`() {
        assertFixtureRed("red/SafeCallStatementDiscard.kt.txt", "SafeCallStatementDiscard.kt")
    }

    @Test
    fun `a bare elvis statement discards its lhs call - compile error`() {
        assertFixtureRed("red/ElvisLhsStatementDiscard.kt.txt", "ElvisLhsStatementDiscard.kt")
    }

    @Test
    fun `a bare elvis statement discards its rhs call - compile error`() {
        assertFixtureRed("red/ElvisRhsStatementDiscard.kt.txt", "ElvisRhsStatementDiscard.kt")
    }

    @Test
    fun `a loop body tail discard is a compile error`() {
        assertFixtureRed("red/LoopBodyTailDiscard.kt.txt", "LoopBodyTailDiscard.kt")
    }

    @Test
    fun `a finally tail discard fires even under a consumed try`() {
        assertFixtureRed("red/FinallyTailDiscard.kt.txt", "FinallyTailDiscard.kt")
    }

    // DR-116: value-transparent wrapper calls — a no-op cast or !! yields exactly the wrapped
    // value, so the bare wrapped statement is the same discard. Pre-fix all three compiled green.
    @Test
    fun `a bare as-cast statement discard is a compile error - DR-116`() {
        assertFixtureRed("red/CastStatementDiscard.kt.txt", "CastStatementDiscard.kt")
    }

    @Test
    fun `a bare safe-cast statement discard is a compile error - DR-116`() {
        assertFixtureRed("red/SafeCastStatementDiscard.kt.txt", "SafeCastStatementDiscard.kt")
    }

    @Test
    fun `a bare bang-bang statement discard is a compile error - DR-116`() {
        assertFixtureRed("red/BangBangStatementDiscard.kt.txt", "BangBangStatementDiscard.kt")
    }

    @Test
    fun `consumed values, consumed branch tails, safe-call and elvis, and lambda tails all compile clean`() {
        val result = fixtures.compile("green/ConsumedMustConsume.kt.txt", "ConsumedMustConsume.kt")
        assertEquals(ExitCode.OK, result.exitCode, result.output)
    }

    private fun assertFixtureRed(resource: String, fileName: String) {
        val result = fixtures.compile(resource, fileName)
        assertEquals(ExitCode.COMPILATION_ERROR, result.exitCode, result.output)
        assertTrue(
            result.output.contains("must be used, not discarded"),
            "the diagnostic should be the @MustConsume discard error, was:\n${result.output}",
        )
    }
}
