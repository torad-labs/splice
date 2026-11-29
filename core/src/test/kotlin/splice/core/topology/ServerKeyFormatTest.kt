package splice.core.topology

import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

internal class ServerKeyFormatTest {
    @Test
    fun `validImportedPrefix accepts ASCII letters, digits, underscore and hyphen within 4 to 64 characters`() {
        assertTrue(ServerKeyFormat.validImportedPrefix("ri_Ab12Cd"))
        assertTrue(ServerKeyFormat.validImportedPrefix("spk_ab12cd34"))
        assertTrue(ServerKeyFormat.validImportedPrefix("gw-prod_1234"))
        assertTrue(ServerKeyFormat.validImportedPrefix("abcd"))
        assertTrue(ServerKeyFormat.validImportedPrefix("A".repeat(IMPORTED_PREFIX_MAX_LENGTH)))

        assertFalse(ServerKeyFormat.validImportedPrefix(""))
        assertFalse(ServerKeyFormat.validImportedPrefix("abc"))
        assertFalse(ServerKeyFormat.validImportedPrefix("a".repeat(IMPORTED_PREFIX_MAX_LENGTH + 1)))
        assertFalse(ServerKeyFormat.validImportedPrefix("ri_Ab 12"))
        assertFalse(ServerKeyFormat.validImportedPrefix("ri/Ab12Cd"))
        assertFalse(ServerKeyFormat.validImportedPrefix("ri_Ab\n12"))
        assertFalse(ServerKeyFormat.validImportedPrefix("ri_Ab.12"))
    }

    @Test
    fun `validPresentedKey accepts printable non-whitespace ASCII keys within 16 to 256 characters`() {
        val foreign = "ri_Ab12Cd_" + "X".repeat(SERVER_KEY_MINTED_LENGTH)
        val splice = "spk_ab12cd34_" + "a".repeat(SERVER_KEY_MINTED_LENGTH)
        assertTrue(ServerKeyFormat.validPresentedKey(foreign))
        assertTrue(ServerKeyFormat.validPresentedKey(splice))
        assertTrue(ServerKeyFormat.validPresentedKey("k".repeat(PRESENTED_KEY_MIN_LENGTH)))
        assertTrue(ServerKeyFormat.validPresentedKey("k".repeat(PRESENTED_KEY_MAX_LENGTH)))
        assertTrue(ServerKeyFormat.validPresentedKey("gw-prod:Ab12.Cd34/Ef56+Gh78="))

        assertFalse(ServerKeyFormat.validPresentedKey(""))
        assertFalse(ServerKeyFormat.validPresentedKey("k".repeat(PRESENTED_KEY_MIN_LENGTH - 1)))
        assertFalse(ServerKeyFormat.validPresentedKey("k".repeat(PRESENTED_KEY_MAX_LENGTH + 1)))
        assertFalse(ServerKeyFormat.validPresentedKey("ri_Ab12Cd_secret with space"))
        assertFalse(ServerKeyFormat.validPresentedKey("ri_Ab12Cd_secret\twith\ttab"))
        assertFalse(ServerKeyFormat.validPresentedKey("ri_Ab12Cd_secret\nline"))
        assertFalse(ServerKeyFormat.validPresentedKey("ri_Ab12Cd_secret\u00e9nonascii"))
    }

    @Test
    fun `validKey and validPrefix keep the Splice-minted shape contract intact`() {
        val foreign = "ri_Ab12Cd_" + "X".repeat(SERVER_KEY_MINTED_LENGTH)
        val splice = "spk_ab12cd34_" + "a".repeat(SERVER_KEY_MINTED_LENGTH)
        assertTrue(ServerKeyFormat.validPrefix("spk_ab12cd34"))
        assertFalse(ServerKeyFormat.validPrefix("ri_Ab12Cd"))
        assertTrue(ServerKeyFormat.validKey(splice))
        assertFalse(ServerKeyFormat.validKey(foreign))
    }
}
