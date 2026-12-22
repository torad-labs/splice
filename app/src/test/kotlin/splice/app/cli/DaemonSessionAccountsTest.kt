package splice.app.cli

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Test
import splice.core.terminal.TerminalOutput
import splice.sessions.list.SessionAccountKeys
import splice.sessions.list.SessionAccountLine

/** The CLI joins the daemon's session accounts by head AND session id (review of adf35c39e, finding 2). */
class DaemonSessionAccountsTest {
    private val accounts = DaemonSessionAccounts(TerminalOutput { })

    private fun row(head: String, availability: String, account: String?, pin: String?): String {
        val fields = listOfNotNull(
            """"session_id":"s-1"""",
            """"head":"$head"""",
            """"availability":"$availability"""",
            account?.let { """"account":"$it"""" },
            pin?.let { """"account_pin":"$it"""" },
        )
        return fields.joinToString(",", "{", "}")
    }

    @Test
    fun `one session id on two heads keeps each head its own account and pin`() {
        val claudex = row("claudex", "live", "primary", "work")
        val grok = row("grok", "live", "team", null)
        val body = """{"sessions":[$claudex,$grok]}"""

        val read = accounts.lines(body)

        assertEquals(SessionAccountLine("primary", "work"), read[SessionAccountKeys.of("claudex", "s-1")])
        assertEquals(SessionAccountLine("team", null), read[SessionAccountKeys.of("grok", "s-1")])
    }

    @Test
    fun `a session reads the model it runs, else the model its requests were served by`() {
        val named = """{"session_id":"s-1","head":"claudex","availability":"live","model":"gpt-6.1-sol"}"""
        val served = """{"session_id":"s-2","head":"claudex","availability":"live","served_model":"gpt-6.1"}"""

        val read = accounts.lines("""{"sessions":[$named,$served]}""")

        assertEquals("gpt-6.1-sol", read[SessionAccountKeys.of("claudex", "s-1")]?.model)
        assertEquals("gpt-6.1", read[SessionAccountKeys.of("claudex", "s-2")]?.model)
    }

    @Test
    fun `a gone registration never overwrites a live one whichever comes last`() {
        val live = row("claudex", "live", "primary", "work")
        val gone = row("claudex", "gone", null, null)

        for (order in listOf("$live,$gone", "$gone,$live")) {
            val read = accounts.lines("""{"sessions":[$order]}""")

            assertEquals(SessionAccountLine("primary", "work"), read[SessionAccountKeys.of("claudex", "s-1")], order)
        }
    }
}
