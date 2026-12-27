package splice.control.mcp

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNotEquals
import org.junit.jupiter.api.Assertions.assertNotNull
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import splice.storage.io.SecureFile
import java.nio.file.Path
import java.util.concurrent.TimeUnit
import kotlin.time.Duration
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.minutes

class McpHostLifecycleTest : McpHostFixture() {

    @Test
    fun `progress after response or timeout never becomes a broadcast`() = runBlocking {
        boot(requestTimeout = 300.milliseconds)
        val a = init()
        val b = init()
        val stream = checkNotNull(host.openStream("fake", b))
        for (op in listOf("late-progress", "timeout-progress")) {
            val body = """{"jsonrpc":"2.0","id":7,"method":"tools/call","params":{"name":"echo",""" +
                """"_meta":{"progressToken":"private-token"},"arguments":{"op":"$op"}}}"""
            host.post("fake", a, body)
            if (op == "timeout-progress") {
                // The host tells the child to stop, which releases the held call; the fake reports each cancel it gets.
                val told = withTimeout(MCP_HOST_STREAM_WAIT_MS) { stream.receive() }
                assertTrue(told.contains("cancelled="), "the timed-out call was not cancelled at the child: $told")
            }
            call(b, 9, "notify")
            val frame = withTimeout(MCP_HOST_STREAM_WAIT_MS) { stream.receive() }
            assertTrue(frame.contains("list_changed"), "orphaned progress escaped its owner: $frame")
        }
    }

    @Test
    fun `a request budget raised while the host runs carries the next request it had refused`(@TempDir dir: Path) =
        runBlocking {
            // mcpRequestTimeoutMs is live, so this is the half that used to need a restart: the SAME host gives up on
            // a held child at 300 ms, the budget is raised with nothing rebuilt, and the next held call is answered.
            boot(requestTimeout = 300.milliseconds)
            val session = init()
            val first = dir.resolve("held-under-the-old-budget")
            val refused = async(Dispatchers.IO) { call(session, 21, "hold", first.toString()) }
            awaitFile(first)
            assertTrue(
                refused.await().toString().contains("did not answer in time"),
                "300 ms is the budget, so the forwarded request must give up and say so",
            )
            assertEquals(
                -32003,
                refused.await().getValue("error").jsonObject.getValue("code").jsonPrimitive.content.toInt(),
                "a request given up on carries its own code, so a caller never matches the words",
            )

            requestBudget = 1.minutes

            val second = dir.resolve("held-under-the-new-budget")
            val carried = async(Dispatchers.IO) { call(session, 22, "hold", second.toString()) }
            awaitFile(second)
            host.post("fake", session, FakeMcpServer.RELEASE)
            assertTrue(
                text(carried.await()).contains("echo="),
                "the raised budget let the same host wait out the same child",
            )
        }

    @Test
    fun `an idle window shortened while the host runs reaps on the next sweep what the old one kept`() =
        runBlocking {
            // mcpIdleTimeoutMs is live, so the sweep asks for the window rather than the one it was built with.
            boot(idleTimeout = 30.minutes)
            val session = init()
            call(session, 1, "echo", "x")
            clock.now += 10.minutes.inWholeMilliseconds
            host.sweep()
            assertTrue(hosted("fake"), "ten minutes idle is inside a thirty minute window")

            idleBudget = 5.minutes

            host.sweep()
            assertFalse(hosted("fake"), "the shortened window reaps on the very next sweep")
        }

    @Test
    fun `a ceiling raised while the host runs keeps the server the old one would have evicted`() = runBlocking {
        // mcpMaxServers is live, read once per spawn attempt, so the raise governs the next attempt.
        boot(maxServers = 1)
        init("fake")
        serverCeiling = 2
        init("fake2")
        assertTrue(hosted("fake"), "the raised ceiling left room, so nothing was evicted for the newcomer")
        assertTrue(hosted("fake2"))
    }

    @Test
    fun `a capacity refusal names the ceiling that refused it, not the one the host was built with`(
        @TempDir dir: Path,
    ) = runBlocking {
        // The reading is taken once per attempt and carried into the eviction path, so these two refusals
        // name different numbers: a second reading could print a ceiling that never applied to the caller.
        boot(maxServers = 1)
        val a = init("fake")
        val held = dir.resolve("fake-is-busy")
        val busy = async(Dispatchers.IO) { call(a, 8, "hold", held.toString()) }
        awaitFile(held)
        val atOne = host.post("fake2", null, MCP_HOST_INIT)
        assertEquals(503, atOne.status)
        assertTrue(atOne.body!!.contains("1 servers"), "the refusal must name the ceiling in force: ${atOne.body}")

        serverCeiling = 2
        val b = init("fake2")
        val alsoHeld = dir.resolve("fake2-is-busy")
        val busy2 = async(Dispatchers.IO) { call(b, 9, "hold", alsoHeld.toString(), name = "fake2") }
        awaitFile(alsoHeld)
        val atTwo = host.post("fake3", null, MCP_HOST_INIT)
        assertEquals(503, atTwo.status)
        assertTrue(atTwo.body!!.contains("2 servers"), "the refusal must name the raised ceiling: ${atTwo.body}")

        host.post("fake", a, FakeMcpServer.RELEASE)
        host.post("fake2", b, FakeMcpServer.RELEASE)
        assertTrue(text(busy.await()).contains("echo="))
        assertTrue(text(busy2.await()).contains("echo="))
    }

    @Test
    fun `a handshake budget raised while the host runs starts the child the old one gave up on`() = runBlocking {
        // mcpInitializeTimeoutMs is live. A zero budget gives up before the child can answer, with no sleep
        // anywhere in the test, and the raise is what lets the very next attempt complete the handshake.
        boot(initializeTimeout = Duration.ZERO)
        val refused = host.post("fake", null, MCP_HOST_INIT)
        assertTrue(
            refused.body!!.contains("did not complete the MCP handshake"),
            "a zero budget cannot admit any handshake: ${refused.body}",
        )
        assertTrue(refused.body.contains("-32003"), "a handshake given up on carries the timeout code too")
        assertFalse(hosted("fake"))

        handshakeBudget = 1.minutes

        val session = init()
        assertTrue(text(call(session, 1, "echo", "ok")).endsWith("echo=ok"), "the raised budget seated the child")
    }

    @Test
    fun `a streamless active operation survives idle sweep and refuses capacity eviction`(@TempDir dir: Path) =
        runBlocking {
            // The fake clock also feeds the in-flight request deadline. Keep that request's deadline
            // beyond the synthetic idle jump; the explicit await below remains the test's short bound.
            boot(maxServers = 1, requestTimeout = 61.minutes)
            val a = init()
            val ready = dir.resolve("operation-started")
            val operation = async(Dispatchers.IO) { call(a, 8, "hold", ready.toString()) }
            awaitFile(ready)
            clock.now += 60.minutes.inWholeMilliseconds
            host.sweep()
            assertTrue(hosted("fake"), "active streamless call was swept")
            assertEquals(503, host.post("fake2", null, MCP_HOST_INIT).status, "active call must not be evicted")
            withTimeout(MCP_HOST_STREAM_WAIT_MS) {
                assertEquals(
                    202,
                    host.post("fake", a, FakeMcpServer.RELEASE).status,
                    "the held child must accept release",
                )
                assertTrue(text(operation.await()).contains("echo="))
            }
        }

    @Test
    fun `overflow forces reinitialize with or without GET and closing its pump releases capacity`() = runBlocking {
        boot(maxServers = 1)
        for (streaming in listOf(false, true)) {
            val session = init()
            val stream = if (streaming) checkNotNull(host.openStream("fake", session)) else null
            call(session, 8, "overflow")
            assertEquals(404, host.post("fake", session, MCP_HOST_LIST).status)
            if (stream != null) {
                assertTrue(withTimeout(MCP_HOST_STREAM_WAIT_MS) { stream.receive() }.contains("reinitialize"))
                assertTrue(withTimeout(MCP_HOST_STREAM_WAIT_MS) { stream.receiveCatching() }.isClosed)
                host.closeStream("fake", session)
            }
        }
        init("fake2")
        assertFalse(hosted("fake"), "a closed overflowed pump cannot prevent capacity eviction")
    }

    @Test
    fun `stopped host cannot initialize a new orphan child`() = runBlocking {
        boot()
        init()
        host.stop()
        assertEquals(503, host.post("fake2", null, MCP_HOST_INIT).status)
        assertFalse(hosted("fake2"))
    }

    @Test
    fun `child stderr is drained and reported without emitting its content`() = runBlocking {
        boot()
        val session = init()
        assertTrue(text(call(session, 1, "stderr")).contains("echo="))
        awaitLogged("child stderr emitted")
        assertFalse(log.contains("synthetic-private-stderr"), "stderr content escaped into operator logs")
        assertEquals(1, log.lines().count { it.contains("child stderr emitted") })
    }

    @Test
    fun `shutdown signals stubborn children together within one grace period`(@TempDir directory: Path) = runBlocking {
        // The children refuse a receipt directory reached through a link, and a Mac's temp directory sits behind one
        // (/var is /private/var), so the test names the real directory it got.
        val receipts = directory.toRealPath().resolve("term-receipts")
        assertEquals(null, SecureFile.ownerOnlyDirectory(receipts))
        boot(shutdownDirectory = receipts)
        val pids = listOf("fake2", "fake3").map { name ->
            text(call(init(name), 1, "echo", "x", name = name)).substringBefore(" ").removePrefix("pid=").toLong()
        }
        val children = pids.map { ProcessHandle.of(it).orElseThrow() }
        val identities = children.map { listOf(it.pid().toString(), it.info().startInstant().orElseThrow().toString()) }
        try {
            host.stop()
            children.indices.forEach { index ->
                val slot = index + 1
                assertEquals(identities[index], FakeMcpTermReceipts.read(receipts.resolve("$slot.term")))
                val overlap = FakeMcpTermReceipts.read(receipts.resolve("$slot.overlap"))
                assertEquals(3, overlap.size)
                assertEquals(
                    identities[1 - index],
                    overlap.take(2),
                    "child $slot did not observe its live peer after TERM",
                )
                val elapsed = overlap[2].toLong()
                assertTrue(
                    elapsed in 0 until FakeMcpTermReceipts.HOST_TERM_GRACE_MS,
                    "child $slot's peer got TERM ${elapsed}ms after it, not within the host's " +
                        "${FakeMcpTermReceipts.HOST_TERM_GRACE_MS}ms grace: the host signalled them one after another",
                )
            }
        } finally {
            // This proves TERM overlap within one grace and actual cleanup, not a total stop budget:
            // production owns distinct shared TERM and forced-reap phases. Await exits without polling.
            children.forEach { child ->
                child.onExit().get(MCP_HOST_STREAM_WAIT_MS, TimeUnit.MILLISECONDS)
                assertFalse(child.isAlive, "owned child ${child.pid()} survived shutdown")
            }
        }
    }

    @Test
    fun `idle sessions retire while another session keeps their shared process alive`() = runBlocking {
        boot()
        val idle = init()
        val active = init()
        clock.now += 20.minutes.inWholeMilliseconds
        call(active, 1, "echo")
        clock.now += 15.minutes.inWholeMilliseconds
        host.sweep()
        assertEquals(1, status("fake")["sessions"]!!.jsonPrimitive.content.toInt(), "the idle session retired")
        assertEquals(200, host.post("fake", active, MCP_HOST_LIST).status)
        // V4-148: the retired id is adopted, not refused — a client whose session was reaped while it
        // was quiet never learns it happened, which is what holding the process across sessions is for.
        assertEquals(200, host.post("fake", idle, MCP_HOST_LIST).status)
        assertEquals(2, status("fake")["sessions"]!!.jsonPrimitive.content.toInt(), "adopted alongside")
    }

    @Test
    fun `crash backoff stays bounded after more than sixty four crashes`() {
        val history = McpChildHistory({ clock.now }, "fake")
        repeat(68) { index ->
            history.started()
            history.exited()
            if (index > 0) assertNotNull(history.admit(), "crash ${index + 1} respawned without backoff")
            clock.now += 61_000L
            assertNull(history.admit(), "crash ${index + 1} still waits after a minute")
        }
    }

    @Test
    fun `a second crash in a row waits before respawning, and calls in between fail in words`() =
        runBlocking {
            boot()
            val a = init()
            val crash = """{"jsonrpc":"2.0","id":9,"method":"tools/call",""" +
                """"params":{"name":"echo","arguments":{"op":"crash"}}}"""
            host.post("fake", a, crash)
            call(a, 1, "echo", "x") // one crash: respawned at once
            host.post("fake", a, crash)
            val refused = json.parseToJsonElement(host.post("fake", a, MCP_HOST_LIST).body!!).jsonObject
            val message = refused["error"]!!.jsonObject["message"]!!.jsonPrimitive.content
            assertTrue(message.contains("keeps crashing"), message)
            clock.now += 6_000L
            assertTrue(text(call(a, 2, "echo", "y")).endsWith("echo=y"), "respawned once the backoff passed")
        }

    @Test
    fun `closing a child that ignores TERM never holds the registry lock`() = runBlocking {
        boot()
        val stubborn = init("fake2")
        call(stubborn, 1, "echo", "x", name = "fake2")
        clock.now += 60.minutes.inWholeMilliseconds
        val sweeper = Thread { host.sweep() }.apply { start() }
        // HostedServer.close logs this line and then enters the TERM grace: the sweeper is now inside
        // the teardown this test times status against (an event, not a 200 ms guess).
        awaitLogged("fake2: closing pid")
        val started = System.nanoTime()
        host.statusJson()
        val waitedMs = (System.nanoTime() - started) / 1_000_000
        sweeper.join()
        assertTrue(waitedMs < 1_000, "status waited ${waitedMs}ms behind the 2 s teardown grace")
        assertFalse(hosted("fake2"))
    }

    @Test
    fun `a crash fails the pending call in words and the next call respawns`() = runBlocking {
        boot()
        val a = init()
        val b = init()
        val first = text(call(a, 1, "echo", "x")).substringBefore(" ")
        val crashed = host.post(
            "fake",
            a,
            """{"jsonrpc":"2.0","id":9,"method":"tools/call","params":{"name":"echo","arguments":{"op":"crash"}}}""",
        )
        assertEquals(200, crashed.status)
        val err = json.parseToJsonElement(crashed.body!!).jsonObject
        assertEquals("9", err["id"]!!.jsonPrimitive.content)
        // The crash can land before or after the host confirms the write; either way the person is told the
        // outcome is unknown and the call was not replayed.
        assertTrue(
            err["error"]!!.jsonObject["message"]!!.jsonPrimitive.content
                .contains("outcome unknown, not replayed"),
            crashed.body,
        )
        val again = text(call(b, 2, "echo", "y")).substringBefore(" ")
        assertNotEquals(first, again, "respawned under a new pid")
    }

    @Test
    fun `a call that crashed the child is not replayed on the one that replaces it`() = runBlocking {
        boot()
        val a = init()
        host.post(
            "fake",
            a,
            """{"jsonrpc":"2.0","id":9,"method":"tools/call","params":{"name":"echo","arguments":{"op":"crash"}}}""",
        )
        // a replayed crash would kill the replacement too, and the call below would fail
        assertTrue(text(call(a, 2, "echo", "after")).endsWith("echo=after"))
    }

    @Test
    fun `ending one session keeps the other's access`() = runBlocking {
        boot()
        val a = init()
        val b = init()
        assertTrue(host.endSession("fake", a))
        assertFalse(host.endSession("fake", a))
        assertEquals(404, host.post("fake", a, MCP_HOST_LIST).status)
        assertTrue(text(call(b, 4, "echo", "still")).endsWith("echo=still"))
    }

    @Test
    fun `idle servers are reaped only when no session streams or speaks within the timeout`() =
        runBlocking {
            boot()
            val a = init()
            call(a, 1, "echo", "x")
            clock.now += 10.minutes.inWholeMilliseconds
            host.sweep()
            assertTrue(hosted("fake"), "still busy within the idle window")
            val stream = checkNotNull(host.openStream("fake", a))
            clock.now += 60.minutes.inWholeMilliseconds
            host.sweep()
            assertTrue(hosted("fake"), "an open stream keeps the server")
            host.closeStream("fake", a)
            stream.cancel()
            clock.now += 60.minutes.inWholeMilliseconds
            host.sweep()
            assertFalse(hosted("fake"), "reaped once idle with no stream")
            // V4-148: the next request brings the server back under the id the client still holds.
            assertEquals(200, host.post("fake", a, MCP_HOST_LIST).status)
            assertTrue(hosted("fake"), "respawned for the adopted session")
        }

    @Test
    fun `a server whose last session ended is idle from then, so the next session reuses it`() =
        runBlocking {
            boot()
            val a = init()
            val pid = text(call(a, 1, "echo", "x")).substringBefore(" ")
            assertTrue(host.endSession("fake", a))
            clock.now += 10.minutes.inWholeMilliseconds
            host.sweep()
            assertTrue(hosted("fake"), "no session, but the last one ended inside the idle window")
            val b = init()
            assertEquals(pid, text(call(b, 2, "echo", "y")).substringBefore(" "), "the same process serves")
            assertTrue(host.endSession("fake", b))
            clock.now += 60.minutes.inWholeMilliseconds
            host.sweep()
            assertFalse(hosted("fake"), "reaped once the idle window has passed since the last session")
        }

    @Test
    fun `at capacity the longest-idle streamless server is evicted for the newcomer`() = runBlocking {
        boot(maxServers = 1)
        val a = init("fake")
        clock.now += 1.minutes.inWholeMilliseconds
        val b = init("fake2")
        assertFalse(hosted("fake"), "evicted")
        assertTrue(hosted("fake2"))
        assertTrue(text(call(b, 1, "echo", "n", name = "fake2")).endsWith("echo=n"))
        assertTrue(log.contains("evicted"), log.toString())
        // V4-148: the evicted server's client is not told to reinitialize either; its next request
        // adopts its id onto a fresh child, which at capacity evicts the newcomer in turn — exactly
        // what an explicit initialize would have done, one round trip earlier.
        assertEquals(200, host.post("fake", a, MCP_HOST_LIST).status)
    }
}
