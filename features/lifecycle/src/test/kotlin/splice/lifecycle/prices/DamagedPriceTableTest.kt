package splice.lifecycle.prices

import com.sun.net.httpserver.HttpServer
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import splice.core.model.PublishedRates
import splice.core.util.EnvReader
import splice.core.util.LogSink
import java.net.InetSocketAddress
import java.nio.file.Files
import java.nio.file.Path

private val NO_TIER = List(6) { "" }
private val NO_PEAK = List(3) { "" }
private val TIER = listOf("200000", "6", "0.6", "22.5", "7.5", "12")

/** A table fetched over HTTP is taken only when every cell of it means something: a row with a tier no token count
 *  reaches, hours no clock shows or a price nothing reads would bill a turn wrong and say nothing. */
class DamagedPriceTableTest {
    private val shipped = checkNotNull(javaClass.getResourceAsStream("/published-rates.tsv")).bufferedReader()
        .use { it.readText() }

    @Volatile
    private var served = shipped
    private val server = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0).apply {
        createContext("/rates.tsv") { exchange ->
            val bytes = served.toByteArray()
            exchange.sendResponseHeaders(200, bytes.size.toLong())
            exchange.responseBody.use { it.write(bytes) }
        }
        start()
    }

    @TempDir
    lateinit var dir: Path

    @AfterEach
    fun stop() {
        server.stop(0)
        PublishedRates.take(shipped)
    }

    private fun tableWith(
        host: String = "api.anthropic.com",
        model: String = "claude-not-yet-9",
        tier: List<String> = NO_TIER,
        peak: List<String> = NO_PEAK,
    ): String = shipped + (listOf(host, model, "3", "0.3", "15", "3.75", "6") + tier + peak).joinToString("\t") + "\n"

    /** Whether a look at [table] put it in use, which keeps a copy of it. */
    private fun taken(table: String): Boolean {
        val copy = dir.resolve("published-rates.tsv")
        val fetch = HttpPriceFetch(EnvReader { "http://127.0.0.1:${server.address.port}/rates.tsv" })
        served = table
        PriceRefresh(copy, { true }, LogSink { }, fetch).look()
        return Files.deleteIfExists(copy)
    }

    @Test
    fun `a fetched table with one cell that means nothing is left aside whole`() {
        val rows = PublishedRates.table().rows
        val damaged = mapOf(
            "no host" to tableWith(host = ""),
            "no model" to tableWith(model = " "),
            "a tier from part of a token" to tableWith(tier = listOf("0.9") + TIER.drop(1)),
            "a tier price and no tier" to tableWith(tier = listOf("", "oops", "", "", "", "")),
            "peak hours and no factor" to tableWith(peak = listOf("", "1-4", "")),
            "peak hours that end before they start" to tableWith(peak = listOf("2", "10-6", "")),
            "peak hours past midnight" to tableWith(peak = listOf("2", "25-27", "")),
            "a day no calendar has" to tableWith().replace(Regex("#! updated \\S+"), "#! updated 2026-99-99"),
        )

        assertEquals(emptyList<String>(), damaged.filterValues(::taken).keys.toList())
        assertEquals(rows, PublishedRates.table().rows)

        assertEquals(true, taken(tableWith(tier = TIER, peak = listOf("2", "0-4,6-24", "weekdays"))))
        assertEquals(rows + 1, PublishedRates.table().rows)
    }
}
