package splice.accounts.availability

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNotNull
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import splice.core.util.LocalTimeText
import java.time.ZoneOffset

class AccountAvailabilityTest {
    private val now = 1_800_000_000L
    private val utc = LocalTimeText(ZoneOffset.UTC)
    private val calculator = AccountAvailability(utc)
    private val formatter = AvailabilitySummaryText(utc)
    private val launchCheck = LaunchAvailabilityCheck(utc)

    @Test
    fun `single-login head at active 7d 100 percent counts as exhausted with 0 of 1 open`() {
        val reset = now + 86_400L
        val accountsJson = """{"accounts":[{"label":null,"display_name":"Grok","kind":"grok-oauth",""" +
            """"provider":"grok","heads":["claude-grok"],"single_login":true,"available":null,""" +
            """"credential_present":true,"five_hour_used_percent":null,"five_hour_current":false,""" +
            """"seven_day_used_percent":100.0,"seven_day_reset_epoch_seconds":$reset,"seven_day_current":true}]}"""
        val context = AvailabilityContext(
            modelsByHead = mapOf("claude-grok" to listOf("claude-grok--grok-4")),
            providersByHead = mapOf("claude-grok" to "grok"),
        )

        val report = checkNotNull(calculator.fromAccountsJson(accountsJson, context, now))
        val grok = report.providers.single()

        assertEquals(AvailabilityStatus.EXHAUSTED, grok.status)
        assertEquals(0, grok.counts.open)
        assertEquals(1, grok.counts.total)
        assertEquals(emptyList<String>(), grok.models.readyModels)
        assertEquals(listOf(HeldModel("claude-grok--grok-4", reset)), grok.models.heldModels)
        assertEquals(reset, grok.earliestResetEpochSeconds)
        assertTrue(grok.reason.contains("0 of 1 login open") && grok.reason.contains("7d at 100%"), grok.reason)
        assertEquals(emptyList<String>(), report.availableModels)
        assertEquals(listOf("grok"), report.unavailableProviders.map { it.provider })
        assertFalse(grok.accounts.single().available)
    }

    @Test
    fun `stale 100 percent window with current false does not mark account exhausted`() {
        val accountsJson = """{"accounts":[{"label":"primary","display_name":"Primary","kind":"chatgpt-oauth",""" +
            """"provider":"codex","heads":["claudex"],"available":true,"credential_present":true,""" +
            """"five_hour_used_percent":100.0,"five_hour_reset_epoch_seconds":${now + 3_600L},""" +
            """"five_hour_current":false,"seven_day_used_percent":100.0,""" +
            """"seven_day_reset_epoch_seconds":${now + 86_400L},"seven_day_current":false}]}"""
        val context = AvailabilityContext(
            modelsByHead = mapOf("claudex" to listOf("claude-codex--gpt-6.2-sol")),
            providersByHead = mapOf("claudex" to "codex"),
        )

        val report = checkNotNull(calculator.fromAccountsJson(accountsJson, context, now))
        val codex = report.providers.single()

        assertEquals(AvailabilityStatus.AVAILABLE, codex.status)
        assertEquals(1, codex.counts.open)
        assertEquals(listOf("claude-codex--gpt-6.2-sol"), codex.models.readyModels)
    }

    @Test
    fun `active 5h 100 percent window and all-models-held account are both exhausted`() {
        val fiveReset = now + 7_200L
        val holdReset = now + 14_400L
        val accountsJson = """{"accounts":[""" +
            """{"label":"a1","display_name":"Alpha","kind":"chatgpt-oauth","provider":"codex",""" +
            """"heads":["claudex"],"available":true,"credential_present":true,""" +
            """"five_hour_used_percent":100.0,"five_hour_reset_epoch_seconds":$fiveReset,"five_hour_current":true},""" +
            """{"label":"a2","display_name":"Beta","kind":"chatgpt-oauth","provider":"codex",""" +
            """"heads":["claudex"],"available":true,"credential_present":true,""" +
            """"models_held":[{"model":"gpt-6.2-sol","until_epoch_seconds":$holdReset,"claim":"limit"}]}]}"""
        val context = AvailabilityContext(
            modelsByHead = mapOf("claudex" to listOf("claude-codex--gpt-6.2-sol")),
            providersByHead = mapOf("claudex" to "codex"),
        )

        val report = checkNotNull(calculator.fromAccountsJson(accountsJson, context, now))
        val codex = report.providers.single()

        assertEquals(AvailabilityStatus.EXHAUSTED, codex.status)
        assertEquals(0, codex.counts.open)
        assertEquals(2, codex.counts.total)
        assertEquals(fiveReset, codex.earliestResetEpochSeconds)
        assertTrue(codex.accounts.all { !it.available })
    }

    @Test
    fun `single model family held leaves other models open and marks account and provider partial`() {
        val fableReset = now + 43_200L
        val weekReset = now + 172_800L
        val accountsJson = """{"accounts":[""" +
            """{"label":"work","display_name":"Work","kind":"client","provider":"claude",""" +
            """"heads":["claude-splice"],"available":true,"credential_present":true,""" +
            """"seven_day_used_percent":41.0,"seven_day_reset_epoch_seconds":$weekReset,"seven_day_current":true,""" +
            """"models_held":[{"model":"fable","until_epoch_seconds":$fableReset,"claim":"seven_day_fable"}]},""" +
            """{"label":"personal","display_name":"Personal","kind":"client","provider":"claude",""" +
            """"heads":["claude-splice"],"available":false,"credential_present":true,""" +
            """"seven_day_used_percent":100.0,"seven_day_reset_epoch_seconds":$weekReset,"seven_day_current":true}]}"""
        val claudeModels = listOf("claude-opus-5-5", "claude-sonnet-5-5", "claude-fable-5-2")
        val context = AvailabilityContext(
            modelsByHead = mapOf("claude-splice" to claudeModels),
            providersByHead = mapOf("claude-splice" to "claude"),
        )

        val report = checkNotNull(calculator.fromAccountsJson(accountsJson, context, now))
        val claude = report.providers.single()

        assertEquals(AvailabilityStatus.PARTIAL, claude.status)
        assertEquals(1, claude.counts.open)
        assertEquals(2, claude.counts.total)
        assertEquals(listOf("claude-opus-5-5", "claude-sonnet-5-5"), claude.models.readyModels)
        assertEquals(listOf(HeldModel("claude-fable-5-2", fableReset)), claude.models.heldModels)
        assertEquals(fableReset, claude.earliestResetEpochSeconds)
        assertTrue(claude.accounts[0].partial && claude.accounts[0].available)
        assertEquals(listOf("claude-opus-5-5", "claude-sonnet-5-5"), claude.accounts[0].details.models.availableModels)
        assertFalse(claude.accounts[1].available)
    }

    @Test
    fun `unauthenticated and offline heads are classified distinctly from quota exhaustion`() {
        val accountsJson = """{"accounts":[""" +
            """{"label":"primary","display_name":"Kimi","kind":"kimi-oauth","provider":"kimi",""" +
            """"heads":["claude-kimi"],"available":false,"credential_present":false,"refusal":"sign in again"},""" +
            """{"label":"primary","display_name":"OpenAI","kind":"chatgpt-oauth","provider":"codex",""" +
            """"heads":["claudex"],"available":true,"credential_present":true}]}"""
        val context = AvailabilityContext(
            modelsByHead = mapOf(
                "claude-kimi" to listOf("claude-kimi--k2"),
                "claudex" to listOf("claude-codex--gpt-6.2-sol"),
            ),
            offlineHeads = setOf("claudex"),
            providersByHead = mapOf("claude-kimi" to "kimi", "claudex" to "codex"),
        )

        val report = checkNotNull(calculator.fromAccountsJson(accountsJson, context, now))
        val byHead = report.providers.associateBy { it.head }

        assertEquals(AvailabilityStatus.UNAUTHENTICATED, byHead.getValue("claude-kimi").status)
        assertEquals(AvailabilityStatus.OFFLINE, byHead.getValue("claudex").status)
        assertEquals(emptyList<String>(), report.availableModels)
        assertEquals(2, report.unavailableProviders.size)
    }

    @Test
    fun `json codec round-trips full report and text helpers format table, footer, and launch warning`() {
        val reset = now + 21_600L
        val accountsJson = """{"accounts":[""" +
            """{"label":"primary","display_name":"Team","kind":"chatgpt-oauth","provider":"codex",""" +
            """"heads":["claudex"],"available":true,"credential_present":true,""" +
            """"seven_day_used_percent":41.0,"seven_day_reset_epoch_seconds":${now + 300_000L},""" +
            """"seven_day_current":true},""" +
            """{"label":"personal","display_name":"Personal","kind":"client","provider":"claude",""" +
            """"heads":["claude-splice"],"available":false,"credential_present":true,""" +
            """"seven_day_used_percent":100.0,"seven_day_reset_epoch_seconds":$reset,"seven_day_current":true}]}"""
        val context = AvailabilityContext(
            modelsByHead = mapOf(
                "claudex" to listOf("claude-codex--gpt-6.2-sol"),
                "claude-splice" to listOf("claude-opus-5-5", "claude-sonnet-5-5"),
            ),
            providersByHead = mapOf("claudex" to "codex", "claude-splice" to "claude"),
            defaultModel = "claude-opus-5-5",
        )

        val report = checkNotNull(calculator.fromAccountsJson(accountsJson, context, now))
        val encoded = AccountAvailabilityJson.encodeString(report)
        val decoded = checkNotNull(AccountAvailabilityJson.decode(encoded))
        assertEquals(report, decoded)

        val filtered = report.filterAvailable()
        assertEquals(listOf("codex"), filtered.providers.map { it.provider })
        assertEquals(emptyList<UnavailableProvider>(), filtered.unavailableProviders)

        val table = formatter.tableLines(report)
        assertTrue(table.first().startsWith("PROVIDER"))
        assertTrue(table.any { it.contains("AVAILABLE") && it.contains("claude-codex--gpt-6.2-sol") })
        assertTrue(table.any { it.contains("EXHAUSTED") && it.contains("0/1") })

        val footer = checkNotNull(formatter.footerLine(report))
        assertTrue(footer.startsWith("Providers: "), footer)
        assertTrue(footer.contains("available: codex (claude-codex--gpt-6.2-sol)"), footer)
        assertTrue(footer.contains("exhausted: claude"), footer)

        val defaultWarn = launchCheck.check(report, requestedModel = null)
        assertNotNull(defaultWarn)
        assertTrue(defaultWarn!!.message.contains("claude-opus-5-5"), defaultWarn.message)
        assertTrue(defaultWarn.message.contains("try --model claude-codex--gpt-6.2-sol"), defaultWarn.message)
        assertEquals(listOf("claude-codex--gpt-6.2-sol"), defaultWarn.availableModels)

        assertNull(launchCheck.check(report, requestedModel = "claude-codex--gpt-6.2-sol"))
    }
}
