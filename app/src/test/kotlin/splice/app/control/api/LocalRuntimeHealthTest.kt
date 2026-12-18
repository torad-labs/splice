// Dec 17, 2026: `splice accounts --available` listed a sleeping rental gateway and a dead tunnel as AVAILABLE. These
// read real runtimes over loopback HTTP and check the table `splice accounts` prints from the result.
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
import java.net.InetSocketAddress

class LocalRuntimeHealthTest {
    private val servers = mutableListOf<HttpServer>()

    @AfterEach
    fun stop() = servers.forEach { it.stop(0) }

    @Test
    fun `a sleeping rental gateway and a dead tunnel leave the available list, and the table says why`() {
        val sleeping = serve(
            200,
            """{"status":"sleeping","ready":false,"gatekeeper_state":"sleeping",""" +
                """"on_demand":{"rents":"GCP TPU v5p-8 spot box","usd_per_hour":4.7}}""",
        )
        val capped = serve(
            200,
            """{"status":"sleeping","ready":false,"on_demand":""" +
                """{"rents":"gcp 4x TPU_V5P spot box (max_price cap)","usd_per_hour":5,"basis":"cap"}}""",
        )
        val llama = serve(200, """{"status":"ok"}""")
        val dead = TestPorts.reserve()
        val urls = mapOf(
            "inkling-tpu" to "http://127.0.0.1:$sleeping/v1",
            "torad-tpu-bench" to "http://127.0.0.1:$capped/v1",
            "bonsai" to "http://127.0.0.1:$llama/v1",
            "bonsai-vast" to "http://127.0.0.1:$dead/v1",
            "realinfer" to "https://203.0.113.7/v1",
        )

        val readings = LocalRuntimeHealth().read(urls)

        assertFalse("realinfer" in readings, "a remote runtime is not asked: its silence here proves nothing")
        val report = AccountAvailability().report(
            urls.keys.map { RuntimeHealth().apply(open(it), readings[it]) },
            defaultModel = null,
        )
        val shown = AvailabilitySummaryText().tableLines(report, availableOnly = true).joinToString("\n")
        assertTrue("bonsai " in shown && "realinfer" in shown, shown)
        assertFalse("inkling-tpu" in shown || "bonsai-vast" in shown, shown)

        val all = AvailabilitySummaryText().tableLines(report).joinToString("\n")
        val inkling = all.lines().single { it.startsWith("inkling-tpu") }
        assertTrue("NOT READY" in inkling, inkling)
        assertTrue(
            "not ready (sleeping); a request rents GCP TPU v5p-8 spot box at about 4.70 USD an hour" in inkling,
            inkling,
        )
        val bench = all.lines().single { it.startsWith("torad-tpu-bench") }
        assertTrue("rents gcp 4x TPU_V5P spot box (max_price cap) at up to 5.00 USD an hour" in bench, bench)
        val vast = all.lines().single { it.startsWith("bonsai-vast") }
        assertTrue("NOT READY" in vast && "runtime not answering at 127.0.0.1:$dead" in vast, vast)
        assertEquals(
            setOf("inkling-tpu", "torad-tpu-bench", "bonsai-vast"),
            report.unavailableProviders.filter { it.status == AvailabilityStatus.NOT_READY }
                .map { it.provider }.toSet(),
        )
        assertEquals(listOf("bonsai-model", "realinfer-model"), report.availableModels)
    }

    @Test
    fun `a runtime still loading its model is not ready, and one with no health route says nothing against it`() {
        val loading = serve(503, """{"error":{"message":"Loading model"}}""")
        val ollama = serve(404, "404 page not found")
        val urls = mapOf("loading" to "http://127.0.0.1:$loading/v1", "ollama" to "http://127.0.0.1:$ollama/v1")

        val readings = LocalRuntimeHealth().read(urls)

        assertEquals(false, readings["loading"]?.ready)
        assertEquals(null, readings["ollama"])
        val ollamaRow = RuntimeHealth().apply(open("ollama"), readings["ollama"])
        assertEquals(AvailabilityStatus.AVAILABLE, ollamaRow.status)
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
