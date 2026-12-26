package splice.upstream.codemode

import org.junit.jupiter.api.Assertions.assertDoesNotThrow
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Test

/** The cases of codex-rs core/tests/suite/scenarios_indirect_namespace_prefixes.rs @ rust-v0.179.0. */
class CodeModePrefixBudgetTest {
    @Test
    fun `the default allowance holds 512 bytes across every table`() {
        assertDoesNotThrow { CodeModePrefixBudget(null).check(tables("")) }
        val refused = assertThrows(IllegalArgumentException::class.java) {
            CodeModePrefixBudget(null).check(tables("x"))
        }
        assertEquals(
            "Model catalog tool description prefixes total 513 UTF-8 bytes, " +
                "exceeding description_prefix_budget_bytes (512)",
            refused.message,
        )
    }

    @Test
    fun `the model's own limit replaces the default in both directions`() {
        assertDoesNotThrow { CodeModePrefixBudget(513u).check(tables("x")) }
        assertThrows(IllegalArgumentException::class.java) { CodeModePrefixBudget(0u).check(tables("")) }
        assertDoesNotThrow { CodeModePrefixBudget(0u).check(listOf(mapOf("alpha" to "  "))) }
    }

    private fun tables(extra: String): List<Map<String, String>> = listOf(
        mapOf("exec" to " ${"é".repeat(254)}$extra ", "view_image" to "v"),
        mapOf("mcp__reports_one" to "m"),
        mapOf("unavailable" to "b"),
        mapOf("reports.one" to "m"),
    )
}
