// A pool credential splice refuses (a symlinked <label>.json) reaches /api/accounts as
// refused, in words, in its own field. Before this the files layer knew and nothing past it did, so the row
// read credential_present false like an orphan and Needs you offered "Sign in again" for a label the writer
// refuses. An orphan stays a plain missing credential: no refusal, so the console still offers the renewal.
package splice.accounts.pool

import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import splice.core.auth.AuthDescription

class RefusedAccountRowTest {
    private val sentence = "'linked' is a symbolic link, and splice does not load a linked credential; " +
        "remove the link and sign in again, or sign in under a different label"

    @Test
    fun `a refused account carries its refusal in words and no credential`() = runBlocking {
        val rows = rows(
            account("primary", credentialPresent = true) to null,
            account("linked", credentialPresent = false) to sentence,
        )

        val linked = rows.getValue("linked")
        assertEquals(sentence, linked["refusal"]?.jsonPrimitive?.content)
        assertEquals("false", linked["credential_present"]?.jsonPrimitive?.content)
        assertEquals("false", linked["can_rename"]?.jsonPrimitive?.content)
        assertEquals("true", linked["can_remove"]?.jsonPrimitive?.content)
    }

    @Test
    fun `an orphan is a missing credential with no refusal so it still renews`() = runBlocking {
        val rows = rows(account("primary", true) to null, account("work", credentialPresent = false) to null)

        val work = rows.getValue("work")
        assertEquals("false", work["credential_present"]?.jsonPrimitive?.content)
        assertEquals("false", work["can_rename"]?.jsonPrimitive?.content)
        assertEquals("true", work["can_remove"]?.jsonPrimitive?.content)
        assertTrue(work.containsKey("refusal"), "the field is always on the row")
        assertEquals(JsonNull, work["refusal"])
    }

    /** Each account with the refusal its own description carries, if any. */
    private suspend fun rows(vararg accounts: Pair<HeadAccountView, String?>): Map<String, JsonObject> = poolRows(
        accounts.map { it.first },
        accounts.associate { (view, refusal) -> view.label to described(view.label, refusal) },
        NOW,
    )

    private fun described(label: String, refusal: String?) = AuthDescription(
        present = refusal == null,
        kind = "chatgpt-oauth",
        fields = mapOf("auth_path" to "/pool/$label.json") + listOfNotNull(refusal?.let { "refusal" to it }),
    )

    private fun account(label: String, credentialPresent: Boolean) = HeadAccountView(
        label = label,
        primary = label == "primary",
        selected = label == "primary",
        available = credentialPresent,
        plan = null,
        credential = HeadAccountCredential(present = credentialPresent),
    )

    private companion object {
        const val NOW = 1_790_630_000L
    }
}
