package splice.control.mcp.hub

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertInstanceOf
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import splice.control.mcp.McpResult
import splice.control.mcp.hub.records.HubHolderRecord
import splice.control.mcp.hub.records.HubHolderScopeClaim
import splice.control.mcp.hub.records.KEY_HEX
import splice.core.util.JsonScalars
import splice.core.util.LogSink
import java.nio.file.Files
import java.nio.file.Path
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.seconds

/** Holder processes on this machine, where a wrong answer about one leaves it running with nobody to stop it. */
class HubHolderProcessTest {
    @TempDir
    lateinit var dir: Path

    @Test
    fun `a start its caller gives up on stops the launcher it began`() = runBlocking {
        val holders = HubHolders(dir, Path.of("/bin/true"), "splice-test.slice", Dispatchers.IO, LogSink {})
        val spec = HubLaunchSpec("unused", emptyList(), emptyMap(), dir, true)
        val starting = launch {
            holders.start(HubStart("c".repeat(KEY_HEX), "slow", null, spec, "tuple"), 30.seconds)
        }
        val launcher = withTimeout(30.seconds) { waiting(holders) }
        assertEquals(0, signalled(launcher), "the launcher waits a second at its gate before it goes on")

        starting.cancelAndJoin()

        assertTrue(signalled(launcher) != 0, "launcher $launcher still runs")
    }

    @Test
    fun `a holder whose record became unreadable is not reported stopped`() {
        val holder = ProcessBuilder("sleep", "60").start()
        try {
            val path = dir.resolve("d".repeat(KEY_HEX) + ".json")
            Files.writeString(
                path,
                """{"server":"kept","state":"live","generation":"g-1","scope":"splice-mcp-kept.scope",""" +
                    """"pid":${holder.pid()}}""",
            )
            val context = HubHolderContext(dir)
            val record = context.records.files.all().single()
            Files.writeString(path, "cut off")

            val stops = HubHolderStops(context.records, context.liveness, context.lifecycle, LogSink {})
            assertInstanceOf(McpResult.Refused::class.java, stops.stop(record, "drained replacement"))
            assertTrue(holder.isAlive)
        } finally {
            holder.destroyForcibly()
        }
    }

    /** The launcher's process id, once its gate is open and the start is waiting for the holder's socket. */
    private suspend fun waiting(holders: HubHolders): Long {
        var launcher: Long? = null
        while (launcher == null) {
            delay(10.milliseconds)
            launcher = holders.records.files.all().firstOrNull { released(holders, it) }
                ?.let { JsonScalars.long(it.body, HubFields.PID) }
        }
        return launcher
    }

    private fun released(holders: HubHolders, record: HubHolderRecord): Boolean {
        val claim: HubHolderScopeClaim? = holders.records.ownership.claim(record)
        return claim != null && holders.records.files.gateReleased(claim)
    }

    private fun signalled(pid: Long): Int = ProcessBuilder("kill", "-0", pid.toString()).start().waitFor()
}
