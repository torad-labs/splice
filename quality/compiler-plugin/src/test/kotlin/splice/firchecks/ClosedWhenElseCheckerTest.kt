// NEW (discipline L4): red/green proof of the closed-`when` wall, as the shipped plugin registers it.
package splice.firchecks

import org.jetbrains.kotlin.cli.common.ExitCode
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.nio.file.Path

class ClosedWhenElseCheckerTest(@TempDir workDir: Path) {
    private val fixtures = FixtureCompiler("closed-when-fixtures", workDir)

    @Test
    fun `an else on an enum when is a compile error`() = assertRed("EnumElse")

    @Test
    fun `an else on a sealed class when is a compile error`() = assertRed("SealedElse")

    @Test
    fun `an else on a sealed interface when is a compile error`() = assertRed("SealedInterfaceElse")

    @Test
    fun `an else on a Boolean when is a compile error`() = assertRed("BooleanElse")

    @Test
    fun `an else on a nullable enum when is a compile error`() = assertRed("NullableEnumElse")

    @Test
    fun `an else on an enum when used as a statement is a compile error`() = assertRed("StatementEnumElse")

    @Test
    fun `exhaustive closed whens and the open whens that need an else all compile clean`() {
        val (exit, output) = fixtures.compile("green/ClosedAndOpenWhens.kt.txt", "ClosedAndOpenWhens.kt")
        assertEquals(ExitCode.OK, exit, output)
    }

    private fun assertRed(name: String) {
        val (exit, output) = fixtures.compile("red/$name.kt.txt", "$name.kt")
        assertEquals(ExitCode.COMPILATION_ERROR, exit, output)
        val diagnostic = output.contains("closedWhen: this `when`")
        assertTrue(diagnostic, "the diagnostic should be the closedWhen error, was:\n$output")
    }
}
