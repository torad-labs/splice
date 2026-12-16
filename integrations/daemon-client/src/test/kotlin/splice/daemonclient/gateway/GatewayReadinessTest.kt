package splice.daemonclient.gateway

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Test
import splice.core.topology.AuthConfig
import splice.core.topology.Dialect
import splice.core.topology.ProviderConfig
import splice.core.topology.RemoteConfig
import splice.core.topology.Topology

class GatewayReadinessTest {
    private val local = Topology(
        providers = mapOf("local" to ProviderConfig(Dialect.OPENAI_CHAT, auth = AuthConfig(kind = "api-key"))),
    )

    @Test
    fun `an empty install offers setup but a saved remote offers terminal commands`() {
        val remote = Topology(remote = mapOf("claude-remote" to RemoteConfig("http://box:3097/door")))
        assertEquals("splice setup", GatewayReadiness(Topology(), null).state.next)
        assertEquals("splice remote", GatewayReadiness(remote, GatewayLineup(emptyList())).state.next)
    }

    @Test
    fun `a declared provider does not justify a launch when the daemon is unavailable or publishes nothing`() {
        val stopped = GatewayReadiness(local, null).state
        assertEquals("Local model availability is unknown.", stopped.status)
        assertEquals("splice status", stopped.next)
        for (provider in listOf(GatewayProvider("local"), GatewayProvider("local", leftOut = "signed out"))) {
            val blocked = GatewayReadiness(local, GatewayLineup(listOf(provider))).state
            assertEquals("No local models available.", blocked.status)
            assertEquals("splice status", blocked.next)
        }
    }

    @Test
    fun `Desktop-only models never become terminal launch choices`() {
        val desktop = GatewayProvider("desktop", desktopOnly = true, servedModels = 2)
        val terminal = GatewayProvider("local", servedModels = 1)
        assertEquals("splice desktop", GatewayReadiness(local, GatewayLineup(listOf(desktop))).state.next)
        val both = GatewayReadiness(local, GatewayLineup(listOf(desktop, terminal)))
        assertEquals("splice launch claude", both.state.next)
        assertEquals(setOf("local"), both.terminal)
    }
}
