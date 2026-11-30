package splice.accounts.availability

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Test
import splice.accounts.pool.GatewayRoster
import splice.accounts.pool.HeadAccountHolds
import splice.accounts.pool.HeadAccountPoolView
import splice.accounts.pool.HeadAccountQuota
import splice.accounts.pool.HeadAccountView
import splice.core.auth.AuthDescription
import splice.core.usage.PlanLimit

class GatewayAvailabilityTest {
    private val models = mapOf("public-a" to "upstream-a", "public-b" to "upstream-b")
    private val gateway = GatewayAvailability()

    @Test
    fun `a model listed without account evidence is neither ready nor known to be exhausted`() {
        val unknown = gateway.provider("external", null, models, 1000, null)
        val report = AccountAvailability().report(listOf(unknown), "public-a")
        assertEquals(report, AccountAvailabilityJson.decode(AccountAvailabilityJson.encodeString(report)))
        assertEquals(AvailabilityStatus.UNKNOWN, unknown.status)
        assertEquals(AccountCounts(null, null), unknown.counts)
        assertEquals(emptyList<String>(), report.availableModels)
        assertEquals(emptyList<UnavailableProvider>(), report.unavailableProviders)
        assertNull(LaunchAvailabilityCheck().check(report, null))
    }

    @Test
    fun `a refusal follows the upstream model through its picker name and leaves the other model ready`() {
        val until = 2000L
        val hold = PlanLimit("seven_day_a", until, model = "upstream-a")
        val quota = HeadAccountQuota(holds = HeadAccountHolds(models = listOf(hold)))
        val account = HeadAccountView("primary", true, false, true, null, quota)
        val roster = GatewayRoster(
            "provider",
            HeadAccountPoolView(null, listOf(account), null),
            mapOf("primary" to AuthDescription(true, "test", emptyMap())),
            singleLogin = true,
        )
        val result = gateway.provider("provider", roster, models, 1000, "test")
        assertEquals(AvailabilityStatus.PARTIAL, result.status)
        assertEquals(listOf("public-b"), result.models.readyModels)
        assertEquals(listOf(HeldModel("public-a", until)), result.models.heldModels)
    }
}
