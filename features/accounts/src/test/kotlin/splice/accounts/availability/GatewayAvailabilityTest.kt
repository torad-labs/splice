package splice.accounts.availability

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Test
import splice.accounts.pool.GatewayRoster
import splice.accounts.pool.HeadAccountCredential
import splice.accounts.pool.HeadAccountHolds
import splice.accounts.pool.HeadAccountPoolView
import splice.accounts.pool.HeadAccountQuota
import splice.accounts.pool.HeadAccountView
import splice.core.auth.AuthDescription
import splice.core.failure.AccountBlock
import splice.core.failure.OwnerStep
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

    @Test
    fun `a login whose plan grants no access leaves the available list and names where its owner changes the plan`() {
        // xAI's 0/0 rate limit and Kimi's "no access to Kimi Code" (Dec 17, 2026) read as open beside every refusal.
        val blocked = HeadAccountCredential(ownerBlock = AccountBlock(OwnerStep.CHANGE_PLAN, "console.x.ai"))
        val account = HeadAccountView("primary", true, false, true, null, credential = blocked)
        val roster = GatewayRoster(
            "xai",
            HeadAccountPoolView(null, listOf(account), null),
            mapOf("primary" to AuthDescription(true, "test", emptyMap())),
            singleLogin = true,
        )
        val report = AccountAvailability().report(listOf(gateway.provider("xai", roster, models, 1000, "test")), null)

        assertEquals(emptyList<ProviderAvailability>(), report.filterAvailable().providers)
        val row = report.providers.single()
        assertEquals(AvailabilityStatus.UNAUTHENTICATED, row.status)
        assertEquals(
            "0 of 1 login open · Blocked: its plan has no access; its owner changes the plan in console.x.ai",
            row.reason,
        )
    }
}
