// NEW (G15): pure unit tests on InvalidGrantLatch — no I/O, no auth-provider wiring. The file
// identity comparison IS the clear (see InvalidGrantLatch.kt); the one invariant worth pinning
// directly is that an unreadable identity (null) never suppresses, on either side of the comparison.
package splice.storage.auth

import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows
import java.io.IOException

class InvalidGrantLatchTest {

    private fun id(
        mtimeMs: Long,
        sizeBytes: Long = 100L,
        contentDigest: String = "unchanged-credential-digest",
    ) = CredentialFileIdentity(mtimeMs, sizeBytes, contentDigest)

    @Test
    fun `latch matches only the exact identity it was latched against`() {
        val latch = InvalidGrantLatch()
        latch.latch(id(100L))
        assertTrue(latch.isLatched(id(100L)))
        assertFalse(latch.isLatched(id(101L)))
        assertFalse(latch.isLatched(null))
    }

    @Test
    fun `latch against an unreadable identity never suppresses - fail open on a stat failure`() {
        val latch = InvalidGrantLatch()
        latch.latch(null)
        assertFalse(latch.isLatched(null))
    }

    @Test
    fun `a digest read failure yields no identity, so the latch can never suppress on it - V4-70`() {
        // The fail-open direction, pinned where it can actually be provoked: CredentialFileDigest.of
        // THROWS on an unreadable path, so every caller's existing best-effort catch collapses it to
        // the null identity that means UNKNOWN. A null identity must never suppress, or a transient
        // I/O error becomes a lockout — the one way this fix could be worse than the bug.
        assertThrows<IOException> {
            CredentialFileDigest.of(java.nio.file.Path.of("/nonexistent/credential-file-that-cannot-be-read"))
        }
        val latch = InvalidGrantLatch()
        latch.latch(null)
        assertFalse(latch.isLatched(null), "a null identity is unknown, not unchanged")
    }
}
