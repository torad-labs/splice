package splice.app

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import splice.core.topology.ServerConfig
import splice.core.topology.Topology
import splice.core.util.EnvReader

class SocketHandoffTest {
    private val topology = Topology()

    private fun resolve(controlPort: Int, topology: Topology = this.topology, vararg env: Pair<String, String>) =
        SocketHandoff(EnvReader { env.toMap()[it] }, pid = 4242).resolve(topology, controlPort)

    @Test
    fun `a daemon started without a socket manager binds every port itself`() {
        assertEquals(Handoff.Nothing, resolve(7000))
        assertNull(AdoptedServing().server())
    }

    @Test
    fun `descriptors addressed to a different process are not touched`() {
        assertEquals(
            Handoff.Nothing,
            resolve(7000, topology, "LISTEN_PID" to "1", "LISTEN_FDS" to "1", "LISTEN_FDNAMES" to "control"),
        )
    }

    @Test
    fun `container mode refuses missing team descriptors instead of binding its own port`() {
        val env = mapOf("LISTEN_PID" to "4242", "LISTEN_FDS" to "1", "LISTEN_FDNAMES" to "control")
        val withServer = Topology(server = ServerConfig(listen = "0.0.0.0:3443", commands = listOf("team")))
        val refused = SocketHandoff(EnvReader(env::get), pid = 4242)
            .resolve(withServer, 7000, SocketMode.Container) as Handoff.Refused
        assertTrue(refused.reasons.any { "missing" in it && "server" in it }, refused.reasons.toString())
    }

    @Test
    fun `a hand-off without names is refused before anything is bound`() {
        val refused = resolve(7000, topology, "LISTEN_PID" to "4242", "LISTEN_FDS" to "1") as Handoff.Refused
        assertTrue(refused.reasons.single().startsWith("malformed"))
    }

    @Test
    fun `server listener name is expected when server listen is configured and validated by descriptor adoption`() {
        val withServer = Topology(server = ServerConfig(listen = "0.0.0.0:3443", commands = listOf("team")))
        val refused = resolve(
            7000,
            withServer,
            "LISTEN_PID" to "4242",
            "LISTEN_FDS" to "2",
            "LISTEN_FDNAMES" to "control:server",
        ) as Handoff.Refused
        // Both control and server reached descriptor inspection (neither was rejected as an unknown extra name).
        assertTrue(refused.reasons.any { "'server'" in it }, refused.reasons.toString())
        assertTrue(refused.reasons.none { "extra:" in it }, refused.reasons.toString())
    }
}
