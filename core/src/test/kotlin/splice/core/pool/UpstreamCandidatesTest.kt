package splice.core.pool

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import splice.core.topology.UpstreamConfig
import splice.core.util.LogSink

internal class UpstreamCandidatesTest {
    @Test
    fun `retired generations and earlier healthy epochs cannot claim a model slot`() {
        val config = UpstreamConfig("member", "http://192.0.2.1/v1")
        val pool = UpstreamPool("box", listOf(config), LogSink {})
        val old = pool.probeStates.single().identity
        pool.checked(old, healthy = true, said = "healthy")
        val initial = candidates(pool)
        val held = (pool.offer(initial, preferred = null) as UpstreamOffer.Held).lease
        assertTrue(initial.stillAllows(held))

        pool.checked(old, healthy = false, said = "down")
        pool.checked(old, healthy = true, said = "healthy")
        assertFalse(initial.stillAllows(held))
        assertEquals(UpstreamOffer.Unavailable, pool.offer(initial, preferred = null))
        held.release()
        val recovered = candidates(pool)

        pool.updateServers(emptyList())
        pool.updateServers(listOf(config))
        pool.checked(pool.probeStates.single().identity, healthy = true, said = "healthy")
        assertEquals(UpstreamOffer.Unavailable, pool.offer(recovered, preferred = null))
        val current = (pool.offer(candidates(pool), preferred = null) as UpstreamOffer.Held).lease
        assertEquals("member", current.name)
        current.release()
    }

    private fun candidates(pool: UpstreamPool): UpstreamCandidates {
        val checked = pool.probeStates.single()
        return UpstreamCandidates(mapOf(checked.identity to checkNotNull(checked.readyEpoch)))
    }
}
