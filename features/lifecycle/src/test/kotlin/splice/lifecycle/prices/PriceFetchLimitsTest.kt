package splice.lifecycle.prices

import com.sun.net.httpserver.HttpServer
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Assertions.assertTimeoutPreemptively
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import splice.core.model.PublishedRates
import splice.core.util.EnvReader
import splice.core.util.LogSink
import java.io.IOException
import java.net.InetSocketAddress
import java.nio.file.Files
import java.nio.file.Path
import java.time.Duration
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors

/** What the daemon takes in for prices is bounded in size and in time, from the network and from its own kept copy. */
class PriceFetchLimitsTest {
    private val shipped = checkNotNull(javaClass.getResourceAsStream("/published-rates.tsv")).bufferedReader()
        .use { it.readText() }
    private val said = StringBuilder()
    private val released = CountDownLatch(1)
    private val workers = Executors.newCachedThreadPool()
    private val server = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0).apply {
        executor = workers
        createContext("/rates.tsv") { exchange ->
            val bytes = shipped.toByteArray()
            exchange.sendResponseHeaders(200, bytes.size.toLong())
            exchange.responseBody.use { it.write(bytes) }
        }
        createContext("/stalled.tsv") { exchange ->
            exchange.sendResponseHeaders(200, 100)
            exchange.responseBody.write('#'.code)
            exchange.responseBody.flush()
            released.await()
            exchange.close()
        }
        start()
    }

    @TempDir
    lateinit var dir: Path

    private fun fetch(path: String, answer: Duration = Duration.ofSeconds(20)) =
        HttpPriceFetch(EnvReader { "http://127.0.0.1:${server.address.port}/$path" }, answer)

    @AfterEach
    fun stop() {
        released.countDown()
        server.stop(0)
        workers.shutdownNow()
        PublishedRates.take(shipped)
    }

    @Test
    fun `an answer that stops part way ends the look instead of holding every later one`() {
        assertTimeoutPreemptively(Duration.ofSeconds(15)) {
            assertThrows(IOException::class.java) { fetch("stalled.tsv", Duration.ofMillis(300)).text() }
        }
    }

    @Test
    fun `a kept copy past the size limit is left aside, and the next look replaces it`() {
        val copy = dir.resolve("published-rates.tsv")
        val rows = PublishedRates.table().rows
        val row = "api.anthropic.com\tclaude-not-yet-9\t3\t0.3\t15\t3.75\t6\t\t\t\t\t\t\t\t\t\n"
        Files.writeString(copy, shipped + row + "# padding\n".repeat(30_000))
        val refresh = PriceRefresh(copy, { true }, LogSink { said.append(it) }, fetch("rates.tsv"))

        refresh.seed()

        assertEquals(rows, PublishedRates.table().rows)
        assertTrue("left aside" in said, said.toString())
        refresh.look()
        assertEquals(shipped, Files.readString(copy))
    }
}
