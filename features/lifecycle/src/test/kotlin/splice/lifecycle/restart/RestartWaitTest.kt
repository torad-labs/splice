// Which compactions a restart waits for when what it found at first no longer holds, and what it does with an answer it
// cannot trust: through the verb against a loopback daemon, and through the daemon's own route.
package splice.lifecycle.restart

import com.sun.net.httpserver.HttpServer
import io.ktor.client.request.get
import io.ktor.client.request.post
import io.ktor.client.statement.bodyAsText
import io.ktor.server.response.ApplicationSendPipeline
import io.ktor.server.routing.get
import io.ktor.server.routing.post
import io.ktor.server.routing.routing
import io.ktor.server.testing.ApplicationTestBuilder
import io.ktor.server.testing.testApplication
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNotNull
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import splice.core.SHIM_VERSION
import splice.core.install.HostSystem
import splice.core.terminal.TerminalOutput
import splice.core.topology.ServerAddress
import splice.core.util.LogSink
import splice.lifecycle.units.ListenerSocketTarget
import splice.lifecycle.units.RestartSockets
import splice.lifecycle.upgrade.CompactionSlot
import java.io.IOException
import java.net.InetSocketAddress
import java.net.URI
import java.nio.file.Files
import java.nio.file.Path
import java.util.concurrent.atomic.AtomicInteger

private const val OLD_BUILD = "old-version"
private const val NEW_BUILD = "new-version"
private const val NONE_RUNNING = "[]"
private const val ONE_COMPACTING =
    """[{"key":"claudex","hands_over":true,"gate":{"inflight":1,"live":[{"compact":true,"age_ms":1000}]}}]"""

internal class RestartWaitTest : UnitRestartRig() {

    private fun served(port: Int): String =
        URI("http://127.0.0.1:$port/health").toURL().openConnection().getInputStream().use { String(it.readBytes()) }

    /** Runs before the unit restarts, where a restart hands the ports to systemd. */
    private class Between(private val change: () -> Unit) : RestartSockets {
        override fun refusal(unit: String, server: ServerAddress?): String? = null
        override fun stopsDaemon(unit: String, listeners: Map<String, ListenerSocketTarget>): Boolean = false
        override fun prepare(unit: String, listeners: Map<String, ListenerSocketTarget>) = change()
    }

    /** A daemon with one compaction, which ends once it has been read [reads] times. */
    private fun compacting(reads: Int): FakeDaemon = FakeDaemon(OLD_BUILD).apply {
        process = ""","pid":101,"launcher":"$SHIM_VERSION""""
        heads = ONE_COMPACTING
        val seen = AtomicInteger()
        onHeads = { if (seen.incrementAndGet() > reads) heads = NONE_RUNNING }
    }

    /** RED before: the wait had left out a compaction the hand-over would have kept, and when the daemon turned out to
     *  have no launcher to hand over with, the whole restart cut it without waiting. */
    @Test
    fun `a daemon that can no longer hand over is not restarted over its compaction`(@TempDir tmp: Path) {
        val daemon = compacting(reads = 3)
        var headsAtRestart = ""
        val ctl = FakeSystemctl(active = true, onRestart = {
            headsAtRestart = daemon.heads
            daemon.version = NEW_BUILD
        })
        try {
            val sockets = Between { daemon.process = ""","pid":101,"launcher":"0"""" }
            val result = command(tmp, daemon.port, ctl).restart(NEW_BUILD, sockets = sockets)

            assertEquals(RestartResult.DONE, result, "$lines")
            assertEquals(NONE_RUNNING, headsAtRestart, "the compaction was still running: $lines")
            assertTrue(NEW_BUILD in served(daemon.port))
        } finally {
            daemon.close()
        }
    }

    /** RED before: the verb said it would not wait and then did, unless a second flag said so too. */
    @Test
    fun `a restart asked for now waits for no compaction`(@TempDir tmp: Path) {
        val daemon = compacting(reads = 2).apply { process = ""","pid":101,"launcher":"0"""" }
        val ctl = FakeSystemctl(active = true, onRestart = { daemon.version = NEW_BUILD })
        try {
            assertEquals(RestartResult.DONE, command(tmp, daemon.port, ctl).restart(NEW_BUILD, now = true), "$lines")
            assertEquals(emptyList<String>(), lines.filter { "waiting for" in it })
            assertTrue(NEW_BUILD in served(daemon.port))
        } finally {
            daemon.close()
        }
    }

    /** RED before: systemctl killed at its deadline may have delivered the signal, and a second one was sent. */
    @Test
    fun `a signal systemctl did not confirm in time is not sent twice`(@TempDir tmp: Path) {
        val daemon = FakeDaemon(OLD_BUILD).apply { process = ""","pid":101,"launcher":"$SHIM_VERSION"""" }
        val ctl = FakeSystemctl(active = true, signalled = 124, onRestart = { daemon.version = NEW_BUILD })
        try {
            assertEquals(RestartResult.DONE, command(tmp, daemon.port, ctl).restart(NEW_BUILD), "$lines")
            assertEquals(1, ctl.calls.count { it[0] == "kill" }, "${ctl.calls}")
            assertTrue(NEW_BUILD in served(daemon.port))
        } finally {
            daemon.close()
        }
    }

    /** RED before: the lookup's partial output was believed though it failed, so a listener two processes share could
     *  read as one process's, and be signalled. */
    @Test
    fun `a port lookup that failed names no process`(@TempDir tmp: Path) {
        val named = ProcessBuilder("/bin/sh", "-c", "sleep 60; :", "splice.jar", "daemon").start()
        val health = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0).apply {
            createContext("/health") { exchange ->
                val body = """{"ok":true,"version":"0.4.0"}""".toByteArray()
                exchange.sendResponseHeaders(200, body.size.toLong())
                exchange.responseBody.use { it.write(body) }
            }
            start()
        }
        try {
            fun owner(exit: Int): DaemonPortOwner {
                val ss = Files.writeString(tmp.resolve("ss-$exit"), "#!/bin/sh\necho pid=${named.pid()}\nexit $exit\n")
                ss.toFile().setExecutable(true)
                val lookup = PortLookup(HostSystem("Linux", "amd64"), tool = ss.toString())
                return DaemonPortOwner(TerminalOutput { lines += it }, lookup = lookup)
            }
            assertNotNull(owner(0).running(health.address.port)?.handle)
            assertNull(owner(1).running(health.address.port)?.handle)
            assertTrue(lines.any { "lookup" in it && "failed" in it }, "$lines")
        } finally {
            health.stop(0)
            named.destroyForcibly()
        }
    }

    private val shutdowns = AtomicInteger()
    private val waits = SupervisorJob()

    /** The daemon's restart routes over [compactions], on a scope that runs a wait at once, in the caller. */
    private fun ApplicationTestBuilder.mount(compactions: CompactionsInFlight) {
        val scope = CoroutineScope(waits + Dispatchers.Unconfined)
        val log = LogSink { lines += it }
        val routes = DaemonRoutes(DaemonRestarts(RestartAfterCompactions(compactions, scope, log, pollMs = 1)))
        routing {
            get("/api/daemon/restart") { routes.statusJson(call) }
            post("/api/daemon/restart") {
                routes.restartJson(call, { shutdowns.incrementAndGet() }, { true })
            }
        }
    }

    /** Asks for a restart and lets the wait it started end: an answer may reach the client before that. */
    private suspend fun ApplicationTestBuilder.restarted() {
        client.post("/api/daemon/restart")
        waits.children.forEach { it.join() }
    }

    private suspend fun ApplicationTestBuilder.status(): String =
        Json.parseToJsonElement(client.get("/api/daemon/restart").bodyAsText())
            .jsonObject.getValue("status").jsonPrimitive.content

    private fun once(slot: CompactionSlot): () -> List<CompactionSlot> {
        val reads = AtomicInteger()
        return { if (reads.incrementAndGet() == 1) listOf(slot) else emptyList() }
    }

    /** RED before: a wait that ended before it was recorded stayed recorded for good, and nothing drained. */
    @Test
    fun `a wait that ends at once drains the daemon`() = testApplication {
        val read = once(CompactionSlot("a", 1))
        mount { read() }
        restarted()
        assertEquals("draining", status())
        assertEquals(1, shutdowns.get())
    }

    /** RED before: a wait that failed was joined by every later request, and the daemon never restarted. */
    @Test
    fun `a wait that fails is said and leaves the daemon able to restart`() = testApplication {
        val read = once(CompactionSlot("a", 1))
        mount(
            object : CompactionsInFlight {
                override fun invoke(): List<CompactionSlot> = read()
                override fun hold(forMs: Long, heads: Collection<String>?): String? = error("the gate is closed")
            },
        )
        restarted()
        assertEquals("idle", status())
        assertTrue(lines.any { "the wait for compactions failed" in it }, "$lines")
        client.post("/api/daemon/restart")
        assertEquals(1, shutdowns.get())
    }

    /** RED before: a client that left before its 202 was written also took the shutdown with it. */
    @Test
    fun `a restart whose caller has gone still restarts`() = testApplication {
        mount { emptyList() }
        application {
            sendPipeline.intercept(ApplicationSendPipeline.Before) { throw IOException("the caller has gone") }
        }
        val answer = runCatching { client.post("/api/daemon/restart?now=1").status.value }.getOrDefault(500)
        assertEquals(500, answer)
        assertEquals(1, shutdowns.get())
    }
}
