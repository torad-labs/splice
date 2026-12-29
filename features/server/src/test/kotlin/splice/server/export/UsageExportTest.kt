// The ledger's hourly export (docs/specs/server-mode.md, F5, ledger-export), as `splice server usage export --now`
// answers it: each row lands in its UTC hour's file once, an hour is rewritten whole when a row joins it, a file taken
// from the target comes back, and a bucket gets one signed PUT per hour under its prefix, its refusal reported in the
// bucket's words and never with the secret.
package splice.server.export

import com.sun.net.httpserver.HttpServer
import io.ktor.http.HttpStatusCode
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.jsonPrimitive
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import splice.core.topology.ServerExport
import splice.server.ledger.LedgerRow
import splice.server.ledger.UsageLedger
import splice.server.ledger.sampleRow
import splice.server.routes.ServerAnswer
import java.net.InetSocketAddress
import java.nio.file.Files
import java.nio.file.Path
import java.security.MessageDigest
import java.time.Clock
import java.time.Instant
import java.time.ZoneOffset
import java.util.HexFormat
import java.util.concurrent.CopyOnWriteArrayList
import javax.crypto.Mac
import javax.crypto.spec.SecretKeySpec
import kotlin.io.path.readText
import kotlin.io.path.relativeTo

internal class UsageExportTest {
    @TempDir lateinit var home: Path

    private var bucket: HttpServer? = null

    @AfterEach
    fun stop() {
        bucket?.stop(0)
    }

    private fun ledger(vararg rows: LedgerRow): UsageLedger = runBlocking {
        UsageLedger(home.resolve("ledger.jsonl"), Dispatchers.IO).also { l -> rows.forEach { l.add(it) } }
    }

    private fun export(config: ServerExport, ledger: UsageLedger, env: Map<String, String> = emptyMap()): UsageExport {
        val clock = Clock.fixed(Instant.parse("2026-11-16T15:00:00Z"), ZoneOffset.UTC)
        val runs = ExportClock(Dispatchers.IO, clock, waiter = {}, ticker = { false })
        return UsageExport(config, ledger, runs) {}.also { it.open(env::get) }
    }

    private fun files(dir: Path): Map<String, String> = Files.walk(dir).use { paths ->
        paths.filter(Files::isRegularFile).toList().associate { it.relativeTo(dir).toString() to it.readText() }
    }

    private fun people(text: String): List<String> =
        text.lines().filter(String::isNotBlank).map { Regex("\"person\":\"([^\"]+)\"").find(it)!!.groupValues[1] }

    @Test
    fun `each row lands once in its UTC hour's file, and exporting again changes nothing`() = runBlocking {
        val out = home.resolve("out")
        val ledger = ledger(
            sampleRow("ann@example.com", at = "2026-11-16T13:59:59Z"),
            sampleRow("bob@example.com", at = "2026-11-16T14:00:00Z"),
            sampleRow("ann@example.com", at = "2026-11-16T14:30:00Z"),
        )
        val export = export(ServerExport(to = "file://$out"), ledger)

        val answer = export.now()
        assertTrue(answer is ServerAnswer.Done, "$answer")
        val first = files(out)
        assertEquals(setOf("splice-usage/2026/11/16/13.jsonl", "splice-usage/2026/11/16/14.jsonl"), first.keys)
        assertEquals(listOf("ann@example.com"), people(first.getValue("splice-usage/2026/11/16/13.jsonl")))
        assertEquals(
            listOf("bob@example.com", "ann@example.com"),
            people(first.getValue("splice-usage/2026/11/16/14.jsonl")),
        )

        export.now()
        assertEquals(first, files(out))
    }

    @Test
    fun `a later row joins its hour whole, and a file taken from the folder comes back`() = runBlocking {
        val out = home.resolve("out")
        val ledger = ledger(sampleRow("ann@example.com", at = "2026-11-16T14:05:00Z"))
        val export = export(ServerExport(to = "file://$out"), ledger)
        export.now()

        ledger.add(sampleRow("cy@example.com", at = "2026-11-16T14:50:00Z"))
        export.now()
        val hour = out.resolve("splice-usage/2026/11/16/14.jsonl")
        assertEquals(listOf("ann@example.com", "cy@example.com"), people(hour.readText()))

        Files.delete(hour)
        export.now()
        assertEquals(listOf("ann@example.com", "cy@example.com"), people(hour.readText()))
    }

    @Test
    fun `an hour from months ago is exported beside today's, each with its own rows`() = runBlocking {
        val out = home.resolve("out")
        val ledger = ledger(
            sampleRow("ann@example.com", at = "2026-03-02T10:05:00Z"),
            sampleRow("bob@example.com", at = "2026-11-16T14:05:00Z"),
            sampleRow("cy@example.com", at = "2026-03-02T10:40:00Z"),
        )

        val answer = export(ServerExport(to = "file://$out"), ledger).now()

        assertEquals("3", (answer as ServerAnswer.Done).body.getValue("rows").jsonPrimitive.content)
        val march = out.resolve("splice-usage/2026/03/02/10.jsonl").readText()
        assertEquals(listOf("ann@example.com", "cy@example.com"), people(march))
        val november = out.resolve("splice-usage/2026/11/16/14.jsonl").readText()
        assertEquals(listOf("bob@example.com"), people(november))
    }

    @Test
    fun `a bucket gets one signed PUT per hour under its prefix`() = runBlocking {
        val puts = CopyOnWriteArrayList<Put>()
        val server = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0).also { bucket = it }
        server.createContext("/") { ex ->
            val headers = ex.requestHeaders.entries.associate { (name, values) -> name.lowercase() to values.single() }
            puts += Put(ex.requestMethod, ex.requestURI.rawPath, headers, ex.requestBody.readBytes().decodeToString())
            ex.sendResponseHeaders(200, -1)
            ex.close()
        }
        server.start()
        val config = ServerExport(
            to = "s3://team-usage/gateway",
            endpoint = "http://127.0.0.1:${server.address.port}",
            region = "us-east-1",
            pathStyle = true,
            accessKeyEnv = "KEY",
            secretKeyEnv = "SECRET",
        )
        val ledger = ledger(
            sampleRow("dee@example.com", at = "2026-11-16T14:05:00Z"),
            sampleRow("dee@example.com", at = "2026-11-16T14:06:00Z"),
        )

        val answer = export(config, ledger, mapOf("KEY" to "AKIDTEST", "SECRET" to "s3-secret")).now()

        assertTrue(answer is ServerAnswer.Done, "$answer")
        val put = puts.single()
        assertEquals("PUT", put.method)
        assertEquals("/team-usage/gateway/splice-usage/2026/11/16/14.jsonl", put.path)
        assertEquals(listOf("dee@example.com", "dee@example.com"), people(put.body))
        assertEquals("20261116T150000Z", put.headers["x-amz-date"])
        assertEquals(authorization(put), put.headers["authorization"])
    }

    /** One request the bucket was sent, its header names in lower case. */
    private data class Put(
        val method: String,
        val path: String,
        val headers: Map<String, String>,
        val body: String,
    )

    /** The Authorization a bucket expects on [put], worked out here from AWS's published Signature Version 4 steps with
     *  the test's own key pair, region and clock. */
    private fun authorization(put: Put): String {
        val payload = sha256(put.body)
        val names = "host;x-amz-content-sha256;x-amz-date"
        val canonical = "${put.method}\n${put.path}\n\nhost:${put.headers["host"]}\n" +
            "x-amz-content-sha256:$payload\nx-amz-date:20261116T150000Z\n\n$names\n$payload"
        val scope = "20261116/us-east-1/s3/aws4_request"
        val toSign = "AWS4-HMAC-SHA256\n20261116T150000Z\n$scope\n${sha256(canonical)}"
        val key = scope.split('/').fold("AWS4s3-secret".encodeToByteArray(), ::hmac)
        val signature = HexFormat.of().formatHex(hmac(key, toSign))
        return "AWS4-HMAC-SHA256 Credential=AKIDTEST/$scope, SignedHeaders=$names, Signature=$signature"
    }

    private fun sha256(text: String): String =
        HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(text.encodeToByteArray()))

    private fun hmac(key: ByteArray, text: String): ByteArray =
        Mac.getInstance("HmacSHA256").apply { init(SecretKeySpec(key, "HmacSHA256")) }.doFinal(text.encodeToByteArray())

    @Test
    fun `a bucket that refuses is reported in its own words, never with the secret`() = runBlocking {
        val server = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0).also { bucket = it }
        server.createContext("/") { ex ->
            check(ex.requestBody.readBytes().isNotEmpty()) { "the PUT carried no hour" }
            val body = "<Error><Code>AccessDenied</Code><Message>Access Denied</Message></Error>".toByteArray()
            ex.sendResponseHeaders(403, body.size.toLong())
            ex.responseBody.use { it.write(body) }
        }
        server.start()
        val config = ServerExport(
            to = "s3://team-usage",
            endpoint = "http://127.0.0.1:${server.address.port}",
            pathStyle = true,
            accessKeyEnv = "KEY",
            secretKeyEnv = "SECRET",
        )
        val ledger = ledger(sampleRow("dee@example.com", at = "2026-11-16T14:05:00Z"))

        val answer = export(config, ledger, mapOf("KEY" to "AKIDTEST", "SECRET" to "s3-secret")).now()

        val refused = answer as ServerAnswer.Refused
        assertEquals(HttpStatusCode.BadGateway, refused.status)
        assertTrue("the bucket answered 403: AccessDenied: Access Denied" in refused.why, refused.why)
        assertFalse("s3-secret" in refused.why)
    }

    @Test
    fun `a bucket whose key is not in the environment names the variables to set`() = runBlocking {
        val config =
            ServerExport(to = "s3://team-usage", accessKeyEnv = "USAGE_S3_KEY", secretKeyEnv = "USAGE_S3_SECRET")
        val ledger = ledger(sampleRow("dee@example.com", at = "2026-11-16T14:05:00Z"))

        val refused = export(config, ledger).now() as ServerAnswer.Refused

        assertTrue("USAGE_S3_KEY and USAGE_S3_SECRET must both be set" in refused.why, refused.why)
    }
}
