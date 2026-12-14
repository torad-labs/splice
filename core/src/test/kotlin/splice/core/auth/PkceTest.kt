// NEW: pins the shared RFC 7636 S256 challenge and URL-safe random token helpers.
package splice.core.auth

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNotEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import java.security.SecureRandom
import java.util.Base64

class PkceTest {

    @Test
    fun `s256 matches RFC 7636 Appendix B test vector`() {
        val expectedVerifier = "dBjftJeZ4CVP-mB92K27uhbUJU1p1r_wW1gFWFOEjXk"
        val vectorBytes = Base64.getUrlDecoder().decode(expectedVerifier)
        val fixedRandom = object : SecureRandom() {
            override fun nextBytes(bytes: ByteArray) {
                vectorBytes.copyInto(bytes)
            }
        }
        val pkce = PkceGenerator.s256(vectorBytes.size, fixedRandom)
        assertEquals(expectedVerifier, pkce.verifier)
        assertEquals("E9Melhoa2OwvFrEMTJguCHaoeK1t8URWbuGJSstw-cM", pkce.challenge)
    }

    @Test
    fun `randomToken produces unpadded URL-safe tokens of the requested entropy length`() {
        val first = PkceGenerator.randomToken(32)
        val second = PkceGenerator.randomToken(32)
        assertEquals(43, first.length)
        assertFalse(first.contains('='))
        assertTrue(first.matches(Regex("[A-Za-z0-9_-]+")))
        assertNotEquals(first, second)
    }
}
