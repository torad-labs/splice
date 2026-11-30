package splice.accounts.availability

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import splice.accounts.pool.GatewayRoster
import splice.accounts.pool.HeadAccountPoolView
import splice.accounts.pool.HeadAccountQuota
import splice.accounts.pool.HeadAccountView
import splice.accounts.pool.HeadAccountWindow
import splice.core.auth.AuthDescription
import splice.core.util.LocalTimeText
import java.time.ZoneOffset

class AccountAvailabilityTest {
    private val now = 1_800_000_000L
    private val utc = LocalTimeText(ZoneOffset.UTC)
    private val gateway = GatewayAvailability()
    private val formatter = AvailabilitySummaryText(utc)
    private val launchCheck = LaunchAvailabilityCheck(utc)

    @Test
    fun `the table, footer and launch warning name gateway providers and follow what each would do with a turn`() {
        val reset = now + 21_600L
        val full = HeadAccountQuota(
            sevenDay = HeadAccountWindow(100.0, now + 300_000L),
            observedAtEpochSeconds = now - 60L,
        )
        val codex = gateway.provider(
            "codex",
            roster("codex", listOf(HeadAccountView("primary", true, true, true, null, full)), emptyMap()),
            mapOf("claude-codex--gpt-6.2-sol" to "gpt-6.2-sol"),
            now,
            "chatgpt-oauth",
        )
        val claude = gateway.provider(
            "claude",
            roster("claude", listOf(HeadAccountView("primary", true, true, false, null)), mapOf("primary" to reset)),
            mapOf("claude-opus-5-5" to "claude-opus-5-5"),
            now,
            "client",
        )
        val report = AccountAvailability(utc).report(listOf(codex, claude), "claude-opus-5-5")

        assertEquals(AvailabilityStatus.AVAILABLE, codex.status)
        assertEquals(100.0, codex.accounts.single().details.usage.sevenDayUsedPercent)
        assertEquals(AvailabilityStatus.EXHAUSTED, claude.status)
        assertEquals(reset, claude.earliestResetEpochSeconds)
        assertEquals(report, AccountAvailabilityJson.decode(AccountAvailabilityJson.encodeString(report)))
        assertFalse("\"head\"" in AccountAvailabilityJson.encodeString(report))
        assertEquals(listOf("codex"), report.filterAvailable().providers.map { it.provider })
        assertEquals(listOf("claude"), report.unavailableProviders.map { it.provider })

        val table = formatter.tableLines(report)
        assertEquals(listOf("codex", "claude"), table.drop(1).map { it.substringBefore(" ") })
        assertTrue(table.any { it.contains("AVAILABLE") && it.contains("1/1") && it.contains("gpt-6.2-sol") })
        assertTrue(table.any { it.contains("EXHAUSTED") && it.contains("0/1") })

        val footer = checkNotNull(formatter.footerLine(report))
        assertTrue(footer.contains("available: codex (claude-codex--gpt-6.2-sol)"), footer)
        assertTrue(footer.contains("exhausted: claude"), footer)

        val warning = checkNotNull(launchCheck.check(report, requestedModel = null))
        assertTrue(warning.message.contains("'claude-opus-5-5' (claude)"), warning.message)
        assertTrue(warning.message.contains("try --model claude-codex--gpt-6.2-sol"), warning.message)
        assertNull(launchCheck.check(report, requestedModel = "claude-codex--gpt-6.2-sol"))
    }

    private fun roster(provider: String, accounts: List<HeadAccountView>, held: Map<String, Long>) = GatewayRoster(
        provider,
        HeadAccountPoolView(null, accounts, null, blockedUntilEpochSecondsByLabel = held),
        accounts.associate { it.label to AuthDescription(true, "test", emptyMap()) },
        singleLogin = accounts.size == 1,
    )
}
