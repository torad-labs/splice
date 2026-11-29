package splice.app.cli.accounts

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import splice.accounts.availability.AccountAvailability
import splice.accounts.availability.AccountAvailabilityJson
import splice.accounts.availability.AccountCounts
import splice.accounts.availability.AvailabilityReport
import splice.accounts.availability.AvailabilityStatus
import splice.accounts.availability.ProviderAvailability
import splice.accounts.availability.ProviderModelAvailability
import splice.accounts.availability.ProviderTarget
import splice.accounts.availability.UnavailableProvider
import splice.core.terminal.TerminalOutput
import splice.core.util.EnvReader
import splice.core.util.JsonScalars
import splice.core.util.LocalTimeText
import splice.daemonclient.ControlReply
import java.time.ZoneOffset

class AccountsCommandTest {
    private val utc = LocalTimeText(ZoneOffset.UTC)

    @Test
    fun `splice accounts renders table, filters with --available, and prints single-line --json`() {
        val report = sampleReport()
        val out = mutableListOf<String>()
        val err = mutableListOf<String>()
        val cmd = AccountsCommand(
            env = EnvReader { null },
            out = TerminalOutput(out::add),
            err = TerminalOutput(err::add),
            availability = fixedSource(report),
            times = utc,
        )

        assertTrue(cmd.run(availableOnly = false, json = false))
        assertTrue(err.isEmpty())
        assertTrue(out[0].startsWith("PROVIDER"))
        assertTrue(out.any { it.contains("codex") && it.contains("AVAILABLE") && it.contains("1/2") })
        assertTrue(out.any { it.contains("claude") && it.contains("EXHAUSTED") && it.contains("0/2") })

        out.clear()
        assertTrue(cmd.run(availableOnly = true, json = false))
        assertEquals(2, out.size)
        assertTrue(out[1].contains("codex"))
        assertFalse(out.any { it.contains("EXHAUSTED") })

        out.clear()
        assertTrue(cmd.run(availableOnly = true, json = true))
        val doc = Json.parseToJsonElement(out.single()).jsonObject
        assertEquals(1, JsonScalars.int(doc, "version"))
        assertEquals(1, doc.getValue("providers").jsonArray.size)
        assertEquals(0, doc.getValue("unavailable_providers").jsonArray.size)
        assertEquals(
            listOf("claude-codex--gpt-6.2-sol"),
            doc.getValue("available_models").jsonArray.mapNotNull(JsonScalars::str),
        )
    }

    @Test
    fun `DaemonAvailabilitySource falls back to accounts and models endpoints on 404 from an older daemon`() {
        val accountsReply = """{"accounts":[""" +
            """{"label":"primary","display_name":"Work","kind":"chatgpt-oauth","provider":"codex",""" +
            """"heads":["claudex"],"available":true,"credential_present":true,""" +
            """"seven_day_used_percent":35.0,"seven_day_reset_epoch_seconds":1900000000,"seven_day_current":true},""" +
            """{"label":null,"display_name":"Grok","kind":"grok-oauth","provider":"grok",""" +
            """"heads":["claude-grok"],"single_login":true,"available":null,"credential_present":true,""" +
            """"seven_day_used_percent":100.0,"seven_day_reset_epoch_seconds":1900000000,"seven_day_current":true}]}"""
        val modelsReply = """{"heads":[""" +
            """{"head":"claudex","provider":"codex","models":[{"id":"claude-codex--gpt-6.2-sol"}]},""" +
            """{"head":"claude-grok","provider":"grok","models":[{"id":"claude-grok--grok-4"}]}]}"""
        val seen = mutableListOf<String>()
        val source = DaemonAvailabilitySource(
            env = EnvReader { null },
            transport = object : AvailabilityTransport {
                override fun get(path: String): ControlReply? {
                    seen += path
                    return when (path) {
                        AVAILABILITY_PATH -> ControlReply(404, """{"error":"not found"}""")
                        ACCOUNTS_PATH -> ControlReply(200, accountsReply)
                        MODELS_PATH -> ControlReply(200, modelsReply)
                        else -> null
                    }
                }
            },
            calculator = AccountAvailability(utc),
        )

        val report = checkNotNull(source.read())
        assertEquals(listOf(AVAILABILITY_PATH, ACCOUNTS_PATH, MODELS_PATH), seen)
        val byProvider = report.providers.associateBy { it.provider }
        assertEquals(AvailabilityStatus.AVAILABLE, byProvider.getValue("codex").status)
        assertEquals(listOf("claude-codex--gpt-6.2-sol"), byProvider.getValue("codex").models.readyModels)
        assertEquals(AvailabilityStatus.EXHAUSTED, byProvider.getValue("grok").status)
    }

    @Test
    fun `DaemonAvailabilitySource parses direct 200 availability reply without fallback calls`() {
        val sample = sampleReport()
        val seen = mutableListOf<String>()
        val source = DaemonAvailabilitySource(
            env = EnvReader { null },
            transport = object : AvailabilityTransport {
                override fun get(path: String): ControlReply? {
                    seen += path
                    return ControlReply(200, AccountAvailabilityJson.encodeString(sample))
                }
            },
        )

        assertEquals(sample, source.read())
        assertEquals(listOf(AVAILABILITY_PATH), seen)
    }

    @Test
    fun `splice accounts fails cleanly when daemon is unreachable`() {
        val out = mutableListOf<String>()
        val err = mutableListOf<String>()
        val cmd = AccountsCommand(
            env = EnvReader { null },
            out = TerminalOutput(out::add),
            err = TerminalOutput(err::add),
            availability = NoAvailability,
        )

        assertFalse(cmd.run(availableOnly = false, json = false))
        assertTrue(out.isEmpty())
        assertTrue(err.single().contains("splice status"), err.toString())
    }

    private fun sampleReport(): AvailabilityReport = AvailabilityReport(
        providers = listOf(
            ProviderAvailability(
                target = ProviderTarget("codex", "claudex"),
                status = AvailabilityStatus.AVAILABLE,
                counts = AccountCounts(open = 1, total = 2),
                models = ProviderModelAvailability(readyModels = listOf("claude-codex--gpt-6.2-sol")),
                earliestResetEpochSeconds = null,
                reason = "1 of 2 logins open (Work, 7d 41%)",
            ),
            ProviderAvailability(
                target = ProviderTarget("claude", "claude-splice"),
                status = AvailabilityStatus.EXHAUSTED,
                counts = AccountCounts(open = 0, total = 2),
                models = ProviderModelAvailability(),
                earliestResetEpochSeconds = 1_800_086_400L,
                reason = "0 of 2 logins open · 7d at 100%, resets Jan 16, 8:00 AM UTC",
            ),
        ),
        availableModels = listOf("claude-codex--gpt-6.2-sol"),
        unavailableProviders = listOf(
            UnavailableProvider(
                provider = "claude",
                head = "claude-splice",
                status = AvailabilityStatus.EXHAUSTED,
                earliestResetEpochSeconds = 1_800_086_400L,
                reason = "0 of 2 logins open · 7d at 100%, resets Jan 16, 8:00 AM UTC",
            ),
        ),
    )

    private fun fixedSource(report: AvailabilityReport?): AvailabilitySource = object : AvailabilitySource {
        override fun read(): AvailabilityReport? = report
    }
}
