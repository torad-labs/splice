package splice.accounts.availability

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import splice.accounts.pool.GatewayRoster
import splice.accounts.pool.HeadAccountPoolView
import splice.accounts.pool.HeadAccountView
import splice.core.auth.AuthDescription

class ServedModelsTest {
    private val gateway = GatewayAvailability()
    private val served = ServedModels()
    private val table = AvailabilitySummaryText()

    private fun openLogin(provider: String) = GatewayRoster(
        provider,
        HeadAccountPoolView(null, listOf(HeadAccountView("primary", true, false, true, null)), null),
        mapOf("primary" to AuthDescription(true, "test", emptyMap())),
        singleLogin = true,
    )

    private fun report(vararg rows: ProviderAvailability) = AccountAvailability().report(rows.toList(), null)

    @Test
    fun `an open login on a provider set to serve none of its models is not available and says why`() {
        // Kimi on Dec 17, 2026: the login was open, its API listed six models, and the gateway served none of them.
        val standing = gateway.provider("kimi", openLogin("kimi"), emptyMap(), 1000, "test")
        val kimi = served.apply(standing, ModelRoster(listed = 6, setToNone = true))
        val ready = served.apply(
            gateway.provider("deepseek", openLogin("deepseek"), mapOf("flash" to "deepseek-flash"), 1000, "test"),
            ModelRoster(listed = 1, setToNone = false),
        )
        val report = report(kimi, ready)

        val all = table.tableLines(report).joinToString("\n")
        val row = Regex(
            """kimi\s+NO MODELS\s+1/1\s+-\s+serves none of its 6 listed models: """ +
                """the Console's Gateway page has it set to none""",
        )
        assertTrue(row.containsMatchIn(all), all)
        val available = table.tableLines(report, availableOnly = true).joinToString("\n")
        assertTrue("kimi" !in available, available)
        assertTrue(Regex("""deepseek\s+AVAILABLE""").containsMatchIn(available), available)
        assertEquals(listOf("flash"), report.availableModels)
    }

    @Test
    fun `a provider whose list came back empty or whose models are all turned off says which`() {
        val empty = served.apply(gateway.provider("a", openLogin("a"), emptyMap(), 1000, "test"), ModelRoster(0, false))
        val off = served.apply(gateway.provider("b", openLogin("b"), emptyMap(), 1000, "test"), ModelRoster(3, false))

        assertEquals("serves no model: its provider listed none", empty.reason)
        assertEquals(
            "serves none of its 3 listed models: the Console's Gateway page has them all turned off",
            off.reason,
        )
        val statuses = report(empty, off).unavailableProviders.map { it.provider to it.status }
        assertEquals(listOf("a" to AvailabilityStatus.NO_MODELS, "b" to AvailabilityStatus.NO_MODELS), statuses)
    }
}
