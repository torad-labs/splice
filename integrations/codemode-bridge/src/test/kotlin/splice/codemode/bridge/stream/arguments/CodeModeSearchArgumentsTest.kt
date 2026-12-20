package splice.codemode.bridge.stream.arguments

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows

class CodeModeSearchArgumentsTest {
    @Test
    fun `a query collection reports the source serde position before its opening byte`() {
        for ((value, kind) in listOf("{}" to "map", "[]" to "sequence")) {
            val error = assertThrows<IllegalArgumentException> {
                CodeModeSearchArguments.observation("{\"query\":$value}")
            }
            assertEquals(
                "failed to parse function arguments: invalid type: $kind, expected a string at line 1 column 9",
                error.message,
            )
        }
    }
}
