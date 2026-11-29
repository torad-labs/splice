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
import java.time.ZoneOffset

/** What `splice usage --json` prints for a daemon's accounts reply. */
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

    private val reply = """{"accounts":[$single,$pooled,$native],""" +
        """"head_pools":{"claude-splice":{"account_pool":""" +
        """{"next_target_label":"native:claude","usual_model":"claude-opus-5-5"}}}}"""

    @Test
    fun `each command lists its logins by the names its next login is given in, with additive availability fields`() {
        val commands = mapOf("claude-splice" to "claude", "claudex" to "claudex", "idle" to "idle")

        val document = usage.document(reply, commands, now)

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
        assertEquals(
            """{"version":1,"commands":[""" +
                """{"head":"claude-splice","command":"claude","next":"native:claude",""" +
                """"next_model":"claude-opus-5-5","status":"available","open_accounts":2,"total_accounts":2,""" +
                """"earliest_reset_epoch_seconds":1794981600,"accounts":[$work,$own]},""" +
                """{"head":"claudex","command":"claudex","next":null,"next_model":null,""" +
                """"status":"available","open_accounts":1,"total_accounts":1,""" +
                """"earliest_reset_epoch_seconds":null,"accounts":[$chatgpt]}]}""",
            document.toString(),
        )
    }

    @Test
    fun `exhausted single-login head at 7d 100 percent reports exhausted status and 0 of 1 open`() {
        val reset = now + 86_400L
        val exhaustedReply = """{"accounts":[{"label":null,"display_name":"Grok","kind":"grok-oauth",""" +
            """"heads":["claude-grok"],"single_login":true,"available":null,"credential_present":true,""" +
            """"seven_day_used_percent":100.0,"seven_day_reset_epoch_seconds":$reset,"seven_day_current":true}]}"""
        val doc = checkNotNull(usage.document(exhaustedReply, mapOf("claude-grok" to "claude-grok"), now))
        val cmd = doc.getValue("commands").jsonArray.single().jsonObject
        assertEquals("exhausted", JsonScalars.str(cmd, "status"))
        assertEquals(0, JsonScalars.int(cmd, "open_accounts"))
        assertEquals(1, JsonScalars.int(cmd, "total_accounts"))
        assertEquals(reset, JsonScalars.long(cmd, "earliest_reset_epoch_seconds"))
        val acct = cmd.getValue("accounts").jsonArray.single().jsonObject
        assertFalse(acct.getValue("available").jsonPrimitive.boolean)
        assertTrue(JsonScalars.str(acct, "unavailable_reason").orEmpty().contains("7d at 100%"))
    }

    @Test
    fun `a reply that is not the accounts reply gives no document`() {
        assertNull(usage.document("""{"error":"unauthorized"}""", emptyMap(), now))
        assertNull(usage.document("not json", emptyMap(), now))
    }
}
