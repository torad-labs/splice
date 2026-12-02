package splice.app.cli

import kotlinx.serialization.json.boolean
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import splice.core.terminal.TerminalOutput
import splice.core.util.JsonScalars
import splice.core.util.LocalTimeText
import splice.daemonclient.gateway.GatewayLineup
import splice.daemonclient.gateway.GatewayProvider
import java.time.ZoneOffset

/** What `splice usage --json` prints for a daemon's accounts reply over its gateway's lineup. Nov 30, 2026: one entry
 *  per provider (document version 2), where version 1 had one per head and left out every provider no head ran; the
 *  tests that pinned the per-head `commands` were rewritten to it. */
class UsageJsonTest {
    private val now = 1_794_540_200L
    private val usage = UsageJson(TerminalOutput {}, TerminalOutput {}, LocalTimeText(ZoneOffset.UTC))

    private val pooled = """{"label":"work","account_labels":{"claude-splice":"account-1"},""" +
        """"display_name":"Work","kind":"client","plan":"max",""" +
        """"email":"someone@example.test","heads":["claude-splice"],""" +
        """"five_hour_used_percent":41.5,"five_hour_reset_epoch_seconds":1794549600,"five_hour_current":true,""" +
        """"seven_day_used_percent":63,"seven_day_reset_epoch_seconds":1794981600,"seven_day_current":true,""" +
        """"seven_day_models":[{"model":"fable","used_percent":82,"resets_at":1794981600}],""" +
        """"models_held":[{"model":"fable","until_epoch_seconds":1794981600,"claim":"limit"}],""" +
        """"observed_at_epoch_seconds":1794540000}"""

    private val single = """{"label":null,"display_name":"ChatGPT","kind":"chatgpt-oauth","plan":"pro",""" +
        """"heads":["claudex"],"five_hour_used_percent":null,"five_hour_current":false,""" +
        """"seven_day_used_percent":12,"seven_day_reset_epoch_seconds":1794900000,"seven_day_current":false,""" +
        """"observed_at_epoch_seconds":1794540100}"""

    private val native = """{"label":"claude","selector_key":"native:claude","account_labels":null,""" +
        """"display_name":"Claude","kind":"client","heads":["claude-splice"]}"""

    private val kimi = """{"label":null,"display_name":"Kimi","kind":"kimi-oauth","provider":"kimi",""" +
        """"heads":["kimi"],"five_hour_used_percent":null,"five_hour_current":false,""" +
        """"seven_day_used_percent":12,"seven_day_reset_epoch_seconds":1794900000,"seven_day_current":false,""" +
        """"observed_at_epoch_seconds":1794540100}"""

    private val reply = """{"accounts":[$single,$pooled,$native,$kimi],""" +
        """"head_pools":{"claude-splice":{"account_pool":""" +
        """{"next_target_label":"native:claude","usual_model":"claude-opus-5-5"}}}}"""

    @Test
    fun `each provider lists its logins by the names its next login is known by`() {
        val lineup = GatewayLineup(
            listOf(
                GatewayProvider("claude", "Claude", booksKey = "claude-splice"),
                GatewayProvider("codex", "ChatGPT", booksKey = "claudex"),
                GatewayProvider("kimi", "Kimi", servedModels = 1),
                GatewayProvider("deepseek", "DeepSeek", servedModels = 1),
            ),
        )

        val document = usage.document(reply, lineup, now)

        val work = """{"label":"account-1","name":"Work","kind":"client","plan":"max",""" +
            """"five_hour":{"used_percent":41.5,"resets_at_epoch_seconds":1794549600,"current":true},""" +
            """"seven_day":{"used_percent":63,"resets_at_epoch_seconds":1794981600,"current":true},""" +
            """"models":[{"model":"fable","used_percent":82,"resets_at_epoch_seconds":1794981600}],""" +
            """"held":[{"model":"fable","until_epoch_seconds":1794981600}],""" +
            """"observed_at_epoch_seconds":1794540000,"available":true,"unavailable_reason":null}"""
        val chatgpt = """{"label":null,"name":"ChatGPT","kind":"chatgpt-oauth","plan":"pro","five_hour":null,""" +
            """"seven_day":{"used_percent":12,"resets_at_epoch_seconds":1794900000,"current":false},""" +
            """"models":[],"held":[],"observed_at_epoch_seconds":1794540100,""" +
            """"available":true,"unavailable_reason":null}"""
        val own = """{"label":"native:claude","name":"Claude","kind":"client","plan":null,"five_hour":null,""" +
            """"seven_day":null,"models":[],"held":[],"observed_at_epoch_seconds":null,""" +
            """"available":true,"unavailable_reason":null}"""
        val moonshot = """{"label":null,"name":"Kimi","kind":"kimi-oauth","plan":null,"five_hour":null,""" +
            """"seven_day":{"used_percent":12,"resets_at_epoch_seconds":1794900000,"current":false},""" +
            """"models":[],"held":[],"observed_at_epoch_seconds":1794540100,""" +
            """"available":true,"unavailable_reason":null}"""
        assertEquals(
            """{"version":2,"providers":[""" +
                """{"provider":"claude","label":"Claude","served":true,"left_out":null,""" +
                """"next":"native:claude","next_model":"claude-opus-5-5","status":"available",""" +
                """"open_accounts":2,"total_accounts":2,""" +
                """"earliest_reset_epoch_seconds":1794981600,"accounts":[$work,$own]},""" +
                """{"provider":"codex","label":"ChatGPT","served":true,"left_out":null,""" +
                """"next":null,"next_model":null,"status":"available","open_accounts":1,"total_accounts":1,""" +
                """"earliest_reset_epoch_seconds":null,"accounts":[$chatgpt]},""" +
                """{"provider":"kimi","label":"Kimi","served":true,"left_out":null,""" +
                """"next":null,"next_model":null,"status":"available","open_accounts":1,"total_accounts":1,""" +
                """"earliest_reset_epoch_seconds":null,"accounts":[$moonshot]}]}""",
            document.toString(),
        )
    }

    @Test
    fun `exhausted single-login provider at 7d 100 percent reports exhausted status and 0 of 1 open`() {
        val reset = now + 86_400L
        val exhaustedReply = """{"accounts":[{"label":null,"display_name":"Grok","kind":"grok-oauth",""" +
            """"heads":["claude-grok"],"single_login":true,"available":null,"credential_present":true,""" +
            """"seven_day_used_percent":100.0,"seven_day_reset_epoch_seconds":$reset,"seven_day_current":true}]}"""
        val lineup = GatewayLineup(listOf(GatewayProvider("grok", booksKey = "claude-grok")))
        val doc = checkNotNull(usage.document(exhaustedReply, lineup, now))
        val entry = doc.getValue("providers").jsonArray.single().jsonObject
        assertEquals("grok", JsonScalars.str(entry, "provider"))
        assertEquals("exhausted", JsonScalars.str(entry, "status"))
        assertEquals(0, JsonScalars.int(entry, "open_accounts"))
        assertEquals(1, JsonScalars.int(entry, "total_accounts"))
        assertEquals(reset, JsonScalars.long(entry, "earliest_reset_epoch_seconds"))
        val acct = entry.getValue("accounts").jsonArray.single().jsonObject
        assertFalse(acct.getValue("available").jsonPrimitive.boolean)
        assertTrue(JsonScalars.str(acct, "unavailable_reason").orEmpty().contains("7d at 100%"))
    }

    @Test
    fun `a provider the gateway left out keeps its logins and says why it is out`() {
        val lineup = GatewayLineup(listOf(GatewayProvider("kimi", "Kimi", leftOut = "it is signed out")))
        val doc = checkNotNull(usage.document("""{"accounts":[$kimi]}""", lineup, now))
        val entry = doc.getValue("providers").jsonArray.single().jsonObject
        assertFalse(entry.getValue("served").jsonPrimitive.boolean)
        assertEquals("it is signed out", JsonScalars.str(entry, "left_out"))
        assertEquals(1, entry.getValue("accounts").jsonArray.size)
    }

    @Test
    fun `a login of a provider the lineup lacks is listed after it, and one only a head held is not`() {
        val doc = checkNotNull(usage.document(reply, GatewayLineup(emptyList()), now))
        val keys = doc.getValue("providers").jsonArray.map { JsonScalars.str(it.jsonObject, "provider") }
        assertEquals(listOf("kimi"), keys)
        assertTrue(doc.getValue("providers").jsonArray.none { it.jsonObject.getValue("served").jsonPrimitive.boolean })
    }

    @Test
    fun `a reply that is not the accounts reply gives no document`() {
        assertNull(usage.document("""{"error":"unauthorized"}""", GatewayLineup(emptyList()), now))
        assertNull(usage.document("not json", GatewayLineup(emptyList()), now))
    }
}
