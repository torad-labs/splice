// What `splice server usage export --now` says of a bucket that refuses at length (docs/specs/server-mode.md, F5,
// ledger-export): the status and the start of the bucket's own reason, never a page of it.
package splice.server.export

import com.sun.net.httpserver.HttpServer
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.runBlocking
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertInstanceOf
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import splice.core.topology.ServerExport
import splice.server.ledger.LedgerRow
import splice.server.ledger.ROUTE_MESSAGES
import splice.server.ledger.UsageLedger
import splice.server.routes.ServerAnswer
import java.net.InetSocketAddress
import java.nio.file.Path
import java.time.Clock
import java.time.Instant
import java.time.ZoneOffset

internal class BucketReasonTest {
    @TempDir lateinit var home: Path

    private val bucket = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0).apply {
        createContext("/") { exchange ->
            exchange.use {
                exchange.requestBody.readAllBytes()
                val message = "m".repeat(5_000)
                val body = "<Error><Code>AccessDenied</Code><Message>$message</Message></Error>".encodeToByteArray()
                exchange.sendResponseHeaders(403, body.size.toLong())
                exchange.responseBody.write(body)
            }
        }
        start()
    }

    @AfterEach
    fun stop() {
        bucket.stop(0)
    }

    @Test
    fun `a long reason from the bucket is cut, and its status and code are still said`() = runBlocking {
        val ledger = UsageLedger(home.resolve("ledger.jsonl"), Dispatchers.IO)
        ledger.add(
            LedgerRow(
                at = "2026-11-16T14:05:00Z",
                person = "dee@example.com",
                device = "spk_test",
                command = "claude-team",
                route = ROUTE_MESSAGES,
                status = 200,
                outcome = "ok",
                durationMs = 40,
            ),
        )
        val config = ServerExport(
            to = "s3://team-usage",
            endpoint = "http://127.0.0.1:${bucket.address.port}",
            pathStyle = true,
            accessKeyEnv = "KEY",
            secretKeyEnv = "SECRET",
        )
        val clock = Clock.fixed(Instant.parse("2026-11-16T15:00:00Z"), ZoneOffset.UTC)
        val export = UsageExport(config, ledger, ExportClock(Dispatchers.IO, clock, waiter = {}, ticker = { false })) {}
        export.open(mapOf("KEY" to "AKIDTEST", "SECRET" to "s3-secret")::get)

        val refused = assertInstanceOf(ServerAnswer.Refused::class.java, export.now())
        val said = refused.why.substringAfter("the bucket answered 403: ")
        assertEquals("AccessDenied: ", said.substringBefore("m"), refused.why)
        // 200 characters of the bucket's words, of which "AccessDenied: " is 14.
        assertEquals(186, said.count { it == 'm' }, refused.why)
    }
}
