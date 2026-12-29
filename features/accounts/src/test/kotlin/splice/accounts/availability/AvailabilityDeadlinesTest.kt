// The time a person is told to wait for is the one of the model or login it stands beside, read off the wire.
package splice.accounts.availability

import io.ktor.client.request.get
import io.ktor.client.statement.bodyAsText
import io.ktor.server.response.respondText
import io.ktor.server.routing.get
import io.ktor.server.routing.routing
import io.ktor.server.testing.testApplication
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Test
import splice.accounts.pool.GatewayRoster
import splice.accounts.pool.HeadAccountCredential
import splice.accounts.pool.HeadAccountHolds
import splice.accounts.pool.HeadAccountPoolView
import splice.accounts.pool.HeadAccountQuota
import splice.accounts.pool.HeadAccountView
import splice.core.failure.AccountBlock
import splice.core.failure.OwnerStep
import splice.core.usage.PlanLimit
import splice.core.util.LocalTimeText

private const val NOW = 100L
private const val SOON = 200L
private const val LATER = 400L

class AvailabilityDeadlinesTest {
    @Test
    fun `a held model keeps its own deadline beside one whose name it contains`() {
        val limits = listOf(PlanLimit("m week", SOON, model = "m"), PlanLimit("m-pro week", LATER, model = "m-pro"))
        val held = login("primary", HeadAccountQuota(holds = HeadAccountHolds(models = limits)))

        val row = served(listOf(held), emptyMap(), mapOf("claude-x--m" to "m", "claude-x--m-pro" to "m-pro"))

        assertEquals(
            listOf(HeldModel("claude-x--m", SOON), HeldModel("claude-x--m-pro", LATER)),
            row.models.heldModels,
        )
    }

    @Test
    fun `an exhausted provider's reason is the one of the login that opens first`() {
        val credit = HeadAccountCredential(ownerBlock = AccountBlock(OwnerStep.ADD_CREDIT, "the provider's site"))
        val unpaid = login("unpaid").copy(available = false, credential = credit)
        val limited = login("limited").copy(available = false)

        val row = served(listOf(unpaid, limited), mapOf("limited" to SOON), mapOf("claude-x--m" to "m"))

        assertEquals("0 of 2 logins open · provider limit, resets ${LocalTimeText().at(SOON)}", row.reason)
    }

    private fun login(label: String, quota: HeadAccountQuota = HeadAccountQuota()) =
        HeadAccountView(label, primary = false, selected = false, available = true, plan = null, quota = quota)

    /** The provider's row as a reader of the availability reply gets it. */
    private fun served(
        logins: List<HeadAccountView>,
        blockedUntil: Map<String, Long>,
        models: Map<String, String>,
    ): ProviderAvailability {
        val pool = HeadAccountPoolView(null, logins, null, blockedUntilEpochSecondsByLabel = blockedUntil)
        val roster = GatewayRoster("x", pool, emptyMap(), singleLogin = false)
        var body = ""
        testApplication {
            application {
                routing {
                    get("/api/accounts/availability") {
                        val row = GatewayAvailability().provider("x", roster, models, NOW, "api-key")
                        val report = AccountAvailability().report(listOf(row), null)
                        call.respondText(AccountAvailabilityJson.encodeString(report))
                    }
                }
            }
            body = client.get("/api/accounts/availability").bodyAsText()
        }
        return requireNotNull(AccountAvailabilityJson.decode(body)) { body }.providers.single()
    }
}
