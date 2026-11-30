// NEW: which ports a restart's stop must see freed, and when that list cannot be trusted. A daemon that answers
// /api/heads with a list the CLI cannot read is running heads nobody can name, so the toml's ports never make
// that stop look complete.
package splice.lifecycle.restart

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import splice.daemonclient.Reading

class StopScopeTest {
    @Test
    fun `a head list the daemon answered but the CLI cannot read keeps the stop degraded beside toml ports`() {
        val scope = StopScope(Reading.Malformed, listOf(TOML_PORT))

        assertEquals(listOf(TOML_PORT), scope.ports)
        assertTrue(scope.degraded, "an unreadable list hides heads the toml cannot name")
        assertTrue(scope.unseen.orEmpty().contains("cannot read"), scope.unseen)
    }

    @Test
    fun `a refused head list leaves the toml ports to stand alone`() {
        val scope = StopScope(Reading.Refused, listOf(TOML_PORT))

        assertEquals(listOf(TOML_PORT), scope.ports)
        assertNull(scope.unseen)
    }

    @Test
    fun `a daemon that lists no head, a providers-only install's, has no head port to warn about`() {
        val scope = StopScope(Reading.Answered(emptyList()), emptyList())

        assertEquals(emptyList<Int>(), scope.ports)
        assertNull(scope.unseen, "a daemon with no heads holds no head port")
    }

    @Test
    fun `a head list that did not answer, with no port in the toml, is degraded and says so`() {
        val scope = StopScope(Reading.Refused, emptyList())

        assertTrue(scope.degraded)
        assertTrue(scope.unseen.orEmpty().contains("did not answer"), scope.unseen)
    }

    @Test
    fun `the daemon's own list and the toml are stopped together`() {
        val scope = StopScope(Reading.Answered(listOf(LIVE_PORT, TOML_PORT)), listOf(TOML_PORT, OTHER_PORT))

        assertEquals(listOf(LIVE_PORT, TOML_PORT, OTHER_PORT), scope.ports)
        assertNull(scope.unseen)
    }

    private companion object {
        const val LIVE_PORT = 40_001
        const val TOML_PORT = 40_002
        const val OTHER_PORT = 40_003
    }
}
