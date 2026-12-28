package splice.codemode

import kotlinx.coroutines.runBlocking
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import splice.codemode.host.HostLaunch
import splice.upstream.codemode.CodeModeCall
import splice.upstream.codemode.CodeModeResult
import splice.upstream.codemode.CodeModeStep

class CodeModeIncrementalRuntimeTest {
    @Test
    fun `partial result retains its unresolved sibling across advances`() = runBlocking {
        runtime().use { host ->
            val cell = host.start("await Promise.all([tools.call('Read', {}), tools.call('Read', {})]);", setOf("Read"))
            val first = calls(cell.advance())
            assertEquals(listOf("1", "2"), first.map(CodeModeCall::id))
            assertEquals(CodeModeStep.WaitingForResults(null), cell.advance(listOf(CodeModeResult("1", "a"))))
            assertTrue(cell.advance(listOf(CodeModeResult("2", "b"))) is CodeModeStep.Completed)
        }
    }

    private fun calls(step: CodeModeStep): List<CodeModeCall> {
        assertTrue(step is CodeModeStep.Calls)
        return (step as CodeModeStep.Calls).calls
    }

    private fun runtime() = JvmCodeModeRuntime(
        launch = HostLaunch(classpath = checkNotNull(System.getProperty("codeMode.testClasspath"))),
    )
}
