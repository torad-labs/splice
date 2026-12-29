package splice.core.topology

import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

internal class ServerKeyFormatTest {
    /** A key another gateway issued and one Splice minted. */
    private val foreign = "ri_Ab12Cd_" + "X".repeat(SERVER_KEY_MINTED_LENGTH)
    private val splice = "spk_ab12cd34_" + "a".repeat(SERVER_KEY_MINTED_LENGTH)

    @Test
    fun `validImportedPrefix accepts ASCII letters, digits, underscore and hyphen within 4 to 64 characters`() {
        assertTrue(ServerKeyFormat.validImportedPrefix("ri_Ab12Cd"))
        assertTrue(ServerKeyFormat.validImportedPrefix("spk_ab12cd34"))
        assertTrue(ServerKeyFormat.validImportedPrefix("gw-prod_1234"))
        assertTrue(ServerKeyFormat.validImportedPrefix("abcd"))
        assertTrue(ServerKeyFormat.validImportedPrefix("A".repeat(64)))

        assertFalse(ServerKeyFormat.validImportedPrefix(""))
        assertFalse(ServerKeyFormat.validImportedPrefix("abc"))
        assertFalse(ServerKeyFormat.validImportedPrefix("a".repeat(65)))
        assertFalse(ServerKeyFormat.validImportedPrefix("ri_Ab 12"))
        assertFalse(ServerKeyFormat.validImportedPrefix("ri/Ab12Cd"))
        assertFalse(ServerKeyFormat.validImportedPrefix("ri_Ab\n12"))
        assertFalse(ServerKeyFormat.validImportedPrefix("ri_Ab.12"))
    }

    @Test
    fun `validPresentedKey accepts printable non-whitespace ASCII keys within 16 to 256 characters`() {
        assertTrue(ServerKeyFormat.validPresentedKey(foreign))
        assertTrue(ServerKeyFormat.validPresentedKey(splice))
        assertTrue(ServerKeyFormat.validPresentedKey("k".repeat(16)))
        assertTrue(ServerKeyFormat.validPresentedKey("k".repeat(256)))
        assertTrue(ServerKeyFormat.validPresentedKey("gw-prod:Ab12.Cd34/Ef56+Gh78="))

        assertFalse(ServerKeyFormat.validPresentedKey(""))
        assertFalse(ServerKeyFormat.validPresentedKey("k".repeat(15)))
        assertFalse(ServerKeyFormat.validPresentedKey("k".repeat(257)))
        assertFalse(ServerKeyFormat.validPresentedKey("ri_Ab12Cd_secret with space"))
        assertFalse(ServerKeyFormat.validPresentedKey("ri_Ab12Cd_secret\twith\ttab"))
        assertFalse(ServerKeyFormat.validPresentedKey("ri_Ab12Cd_secret\nline"))
        assertFalse(ServerKeyFormat.validPresentedKey("ri_Ab12Cd_secret\u00e9nonascii"))
    }

    @Test
    fun `validKey and validPrefix keep the Splice-minted shape contract intact`() {
        assertTrue(ServerKeyFormat.validPrefix("spk_ab12cd34"))
        assertFalse(ServerKeyFormat.validPrefix("ri_Ab12Cd"))
        assertTrue(ServerKeyFormat.validKey(splice))
        assertFalse(ServerKeyFormat.validKey(foreign))
    }
}
