// `[server]`'s load, streaming and drain settings at boot (#791, docs/specs/server-mode.md): the caps on what the whole
// server holds, the answer a turn past them gets, the deadline on a silent stream and the drain at stop, as
// `check-config` lets them through or refuses each by its key and its reason.
package splice.topology

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertInstanceOf
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

class ServerLoadConfigFindingsTest : TeamServerConfigFixture() {
    @Test
    fun `the server's load caps, its stream idle deadline and its drain boot when they can be served`() {
        val lines = """
            stream_idle_seconds = 120
            drain_seconds = 30
            [server.limits]
            inflight_total = 4
            inflight_per_upstream = 2
            busy_status = 503
            busy_retry_after = 10
            busy_message = "The GPUs are busy; try again shortly."
        """.trimIndent()
        val read = ConfigFindings.read(server(lines) + head(), directory, configDir = directory)
        val server = assertInstanceOf(ConfigRead.Ready::class.java, read, read.toString()).topology.server
        assertEquals(4, server.limits.inflightTotal)
        assertEquals(2, server.limits.inflightPerUpstream)
        assertEquals(503, server.limits.busyStatus)
        assertEquals(10, server.limits.busyRetryAfter)
        assertEquals("The GPUs are busy; try again shortly.", server.limits.busyMessage)
        assertEquals(120, server.streamIdleSeconds)
        assertEquals(30, server.drainSeconds)
        val plain = assertInstanceOf(ConfigRead.Ready::class.java, ConfigFindings.read(server() + head(), directory))
        assertNull(plain.topology.server.limits.busyStatus, "a server that sets no busy_status gets splice's own 429")
        val idle = plain.topology.server.streamIdleSeconds
        assertEquals(0, idle, "a silent stream is ended though the operator asked for no deadline")
    }

    @Test
    fun `a load cap, a busy answer, a stream idle deadline or a drain that cannot be served is each refused`() {
        val lines = """
            stream_idle_seconds = -1
            drain_seconds = 901
            [server.limits]
            inflight_total = -1
            inflight_per_upstream = -2
            busy_status = 500
            busy_retry_after = -5
        """.trimIndent()
        val found = refused(server(lines) + head())
        assertEquals(
            setOf(
                "server.stream_idle_seconds",
                "server.drain_seconds",
                "server.limits.inflight_total",
                "server.limits.inflight_per_upstream",
                "server.limits.busy_status",
                "server.limits.busy_retry_after",
            ),
            found.map { it.path }.toSet(),
        )
        val status = found.single { it.path == "server.limits.busy_status" }.message
        assertTrue(listOf("429", "503").all(status::contains), status)
    }

    @Test
    fun `drain_seconds accepts long drains up to default 900s and respects configurable drain_max_seconds`() {
        val defaultLong = ConfigFindings.read(
            server("drain_seconds = 900") + head(),
            directory,
            configDir = directory,
        )
        val defaultServer = assertInstanceOf(ConfigRead.Ready::class.java, defaultLong, defaultLong.toString())
            .topology.server
        assertEquals(900, defaultServer.drainSeconds)
        assertEquals(900, defaultServer.drainMaxSeconds)

        val customMax = ConfigFindings.read(
            server("drain_max_seconds = 1800\ndrain_seconds = 1200") + head(),
            directory,
            configDir = directory,
        )
        val customServer = assertInstanceOf(ConfigRead.Ready::class.java, customMax, customMax.toString())
            .topology.server
        assertEquals(1800, customServer.drainMaxSeconds)
        assertEquals(1200, customServer.drainSeconds)

        val overCustom = refused(server("drain_max_seconds = 120\ndrain_seconds = 121") + head())
        assertEquals(setOf("server.drain_seconds"), overCustom.map { it.path }.toSet())
        assertTrue("120" in overCustom.single().message, overCustom.single().message)

        val badMaxZero = refused(server("drain_max_seconds = 0") + head())
        assertEquals(setOf("server.drain_max_seconds"), badMaxZero.map { it.path }.toSet())

        val badMaxTooHigh = refused(server("drain_max_seconds = 3601") + head())
        assertEquals(setOf("server.drain_max_seconds"), badMaxTooHigh.map { it.path }.toSet())
    }
}
