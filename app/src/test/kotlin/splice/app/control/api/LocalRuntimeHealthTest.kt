// A local provider whose runtime was down read AVAILABLE beside its open login. These read real runtimes over loopback
// HTTP and check the table `splice accounts` prints from the result.
package splice.app.control.api

import com.sun.net.httpserver.HttpServer
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import splice.accounts.availability.AccountAvailability
import splice.accounts.availability.AccountCounts
import splice.accounts.availability.AvailabilityStatus
import splice.accounts.availability.AvailabilitySummaryText
import splice.accounts.availability.ProviderAvailability
import splice.accounts.availability.ProviderModelAvailability
import splice.accounts.availability.RuntimeHealth
import splice.core.testing.TestPorts
import splice.core.util.HandledFailures
import splice.upstream.transport.LocalHttp
import java.net.InetSocketAddress
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import kotlin.concurrent.thread

private const val LATE_S = 10L

class LocalRuntimeHealthTest {
    private val servers = mutableListOf<HttpServer>()

    @AfterEach
    fun stop() = servers.forEach { it.stop(0) }

    @Test
    fun `a runtime that does not answer leaves the available list, and the table says why`() {
        val llama = serve(200, """{"status":"ok"}""")
        val dead = TestPorts.reserve()
        val urls = mapOf(
            "llama" to "http://127.0.0.1:$llama/v1",
            "down" to "http://127.0.0.1:$dead/v1",
            "remote" to "https://203.0.113.7/v1",
        )

        val readings = LocalRuntimeHealth().read(urls)

        assertFalse("remote" in readings, "a remote runtime is not asked: its silence here proves nothing")
        val report = AccountAvailability().report(
            urls.keys.map { RuntimeHealth().apply(open(it), readings[it]) },
            defaultModel = null,
        )
        val shown = AvailabilitySummaryText().tableLines(report, availableOnly = true).joinToString("\n")
        assertTrue("llama " in shown && "remote " in shown, shown)
        assertFalse("down " in shown, shown)

        val all = AvailabilitySummaryText().tableLines(report).joinToString("\n")
        val down = all.lines().single { it.startsWith("down ") }
        assertTrue("NOT READY" in down && "runtime not answering at 127.0.0.1:$dead" in down, down)
        assertEquals(
            setOf("down"),
            report.unavailableProviders.filter { it.status == AvailabilityStatus.NOT_READY }
                .map { it.provider }.toSet(),
        )
        assertEquals(listOf("llama-model", "remote-model"), report.availableModels)
    }

    @Test
    fun `a runtime still loading its model is not ready, and one with no health route says nothing against it`() {
        val loading = serve(503, """{"error":{"message":"Loading model"}}""")
        val ollama = serve(404, "404 page not found")
        val urls = mapOf("loading" to "http://127.0.0.1:$loading/v1", "ollama" to "http://127.0.0.1:$ollama/v1")

        val readings = LocalRuntimeHealth().read(urls)

        assertEquals("runtime at 127.0.0.1:$loading is loading", readings["loading"]?.note)
        assertEquals(null, readings["ollama"])
        val ollamaRow = RuntimeHealth().apply(open("ollama"), readings["ollama"])
        assertEquals(AvailabilityStatus.AVAILABLE, ollamaRow.status)
    }

    @Test
    fun `a read that ignores its interruption does not hold the answer past its time`() {
        val release = CountDownLatch(1)
        val deaf = LocalHttp { _, _, _ ->
            while (release.count > 0) {
                try {
                    release.await()
                } catch (failure: InterruptedException) {
                    HandledFailures.record("test.deaf_runtime", failure)
                }
            }
            null
        }
        // Without the bound the read below ends only when this releases it, long after its time.
        val late = thread {
            val _ = release.await(LATE_S, TimeUnit.SECONDS)
            release.countDown()
        }
        val started = System.nanoTime()

        val readings = LocalRuntimeHealth(waitMs = 100L, http = deaf).read(mapOf("deaf" to "http://127.0.0.1:9/v1"))

        val took = TimeUnit.NANOSECONDS.toSeconds(System.nanoTime() - started)
        release.countDown()
        late.join()
        assertTrue(took < LATE_S, "the read held the answer ${took}s")
        assertEquals(setOf("deaf"), readings.keys)
    }

    private fun open(key: String) = ProviderAvailability(
        provider = key,
        status = AvailabilityStatus.AVAILABLE,
        counts = AccountCounts(1, 1),
        models = ProviderModelAvailability(readyModels = listOf("$key-model")),
        earliestResetEpochSeconds = null,
        reason = "1 of 1 login open (primary)",
    )

    private fun serve(status: Int, body: String): Int {
        val server = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
        server.createContext("/health") { exchange ->
            val bytes = body.toByteArray()
            exchange.sendResponseHeaders(status, bytes.size.toLong())
            exchange.responseBody.use { it.write(bytes) }
        }
        server.start()
        servers += server
        return server.address.port
    }
}
