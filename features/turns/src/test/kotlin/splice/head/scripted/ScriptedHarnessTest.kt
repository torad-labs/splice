// The harness's own promises, which every test built on it leans on: what the scripted provider puts on the wire, what
// the client reader makes of it, what the relay does with a provider that is gone, and that a stop reaches everything
// it started. Each runs over a real loopback connection.
package splice.head.scripted

import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Runnable
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.runTest
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import splice.core.testing.TestPorts
import splice.dialect.anthropic.PassthroughProvider
import splice.dialect.anthropic.PassthroughQuirks
import splice.upstream.Provider
import java.net.ConnectException
import java.net.InetAddress
import java.net.ServerSocket
import java.net.Socket
import java.net.URI
import java.nio.file.Path
import java.util.concurrent.ConcurrentLinkedQueue
import kotlin.coroutines.CoroutineContext
import kotlin.time.Duration.Companion.hours

/** Enough requests at once that two of them reach the provider together. */
private const val AT_ONCE = 64

/** How long a read of a connection that should have ended waits before the test fails. */
private const val READ_MS = 10_000

private const val IPV4_LOOPBACK = "127.0.0.1"

class ScriptedHarnessTest {
    /** Runs [block] with a scripted provider and a client that asks it directly, with no head between. */
    private suspend fun asking(
        time: VirtualTime = VirtualTime(autoAdvance = true),
        block: suspend (ScriptedProvider, ClientReader) -> Unit,
    ) {
        val provider = ScriptedProvider(time)
        provider.start()
        try {
            ClientReader(URI(provider.baseUrl).port, "scripted-model").use { block(provider, it) }
        } finally {
            provider.release()
            provider.stop()
        }
    }

    @Test
    fun `text a block opens with is read before its deltas`() = runTest {
        asking { provider, client ->
            provider.script(
                reply {
                    event("""{"type":"content_block_start","index":0,"content_block":{"type":"text","text":"A"}}""")
                    event("""{"type":"content_block_delta","index":0,"delta":{"type":"text_delta","text":"B"}}""")
                },
            )

            val answer = client.send()

            assertEquals("AB", answer.text, answer.describe())
        }
    }

    @Test
    fun `an event whose data spans lines arrives whole under one name`() = runTest {
        asking { provider, client ->
            provider.script(reply { event("A\n\nB", "note"); event("C") })

            assertEquals(listOf(SseEvent("note", "A\n\nB"), SseEvent(null, "C")), client.send().events)
        }
    }

    @Test
    fun `a body ends the reply even after the stream began`() = runTest {
        asking { provider, client ->
            // The hold is released only once the answer was read, so a reply that went on to it never ends.
            provider.script(reply { event("{}"); body("{}"); hold(); event("after the body") })

            val answer = client.send()

            assertEquals(listOf(SseEvent(null, "{}")), answer.events)
            assertEquals(false, answer.cut, answer.describe())
        }
    }

    @Test
    fun `requests that arrive together take the scripted replies in the order they are logged`() = runTest {
        asking { provider, client ->
            provider.script(*Array(AT_ONCE) { n -> reply { body("$n") } })

            val answers = List(AT_ONCE) { n ->
                val asked = "request-$n."
                async { asked to client.send(ClientRequest(text = asked)).body }
            }.awaitAll().toMap()

            val logged = provider.requests.map { request -> answers.keys.single { it in request.body } }
            assertEquals(List(AT_ONCE) { "$it" }, logged.map { answers.getValue(it) })
        }
    }

    @Test
    fun `a wait the clock woke is not counted as parked, even before it runs`() = runTest {
        val time = VirtualTime()
        asking(time) { provider, client ->
            provider.script(reply { delay(1.hours); body("late") })
            val stream = client.open()
            // This wait resumes on the test's own dispatcher, so it cannot run before the count below is read.
            val waiting = launch { time.sleepUntil(1.hours) }
            time.awaitParked(2)

            time.advanceBy(1.hours)

            assertEquals(0, time.parkedNow())
            assertEquals(2L, time.parksSoFar())
            assertEquals("late", stream.finish().body)
            waiting.join()
        }
    }

    @Test
    fun `a request hung up before it was sent ends as a cut answer`() = runTest {
        val queued = ConcurrentLinkedQueue<Runnable>()
        val held = object : CoroutineDispatcher() {
            override fun dispatch(context: CoroutineContext, block: Runnable) {
                queued += block
            }
        }
        asking { provider, _ ->
            val reader = ClientReader(URI(provider.baseUrl).port, "scripted-model", held)
            val hungUp = reader.open()
            hungUp.hangUp()
            val closed = reader.open()
            reader.close()

            generateSequence { queued.poll() }.forEach { it.run() }

            for (stream in listOf(hungUp, closed)) {
                assertTrue(stream.finished, "an answer that never began is over")
                assertTrue(stream.soFar().cut, stream.soFar().describe())
            }
            assertEquals(emptyList<ProviderRequest>(), provider.requests)
        }
    }

    @Test
    fun `a relay closes a connection its provider refused and carries the next one`() {
        val target = TestPorts.reserve()
        PathRelay(target).use { relay ->
            dial(relay.port).use { refused ->
                assertEquals(-1, refused.getInputStream().read(), "the refused connection ends")
            }
            ServerSocket(target, 1, InetAddress.getByName(IPV4_LOOPBACK)).use { back ->
                assertEquals('a'.code, carried('a'.code, relay, back))
            }
        }
    }

    private fun dial(port: Int): Socket = Socket(IPV4_LOOPBACK, port).apply { soTimeout = READ_MS }

    /** What [provider] reads when a client of [relay] writes [byte]. */
    private fun carried(byte: Int, relay: PathRelay, provider: ServerSocket): Int = dial(relay.port).use { client ->
        client.getOutputStream().write(byte)
        provider.soTimeout = READ_MS
        provider.accept().use { it.getInputStream().read() }
    }

    @Test
    fun `a head that fails to stop leaves no other head or provider running`(@TempDir tmp: Path) = runTest {
        val heads = ScriptedHeads(tmp, VirtualTime(autoAdvance = true))
        for (name in listOf("first", "second")) {
            heads.custom(name) { tuning, _ ->
                object : Provider by PassthroughProvider(tuning, PassthroughQuirks(tuning.key)) {
                    override fun onHeadStop(): Unit = error("$name did not stop")
                }
            }
        }
        val last = heads.anthropic().port
        val provider = URI(heads.provider.baseUrl).port

        val failure = runCatching { heads.stop() }.exceptionOrNull()

        assertEquals("first did not stop", failure?.message)
        assertEquals(listOf("second did not stop"), failure?.suppressed?.map { it.message })
        for (port in listOf(last, provider)) {
            assertThrows(ConnectException::class.java) { Socket(IPV4_LOOPBACK, port).close() }
        }
    }
}
