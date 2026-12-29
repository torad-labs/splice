// Server mode P3 (docs/specs/server-mode.md, F14): durable state snapshots & fail-closed startup restore.
//   - Snapshots keys, people, budgets, ledger, and audit log to folder or S3-compatible bucket.
//   - Restores automatically on a fresh empty `<state>/server` folder so existing keys and settings survive disk loss.
//   - Fails closed on startup when local state is empty and the backup store is unreachable or corrupt.
package splice.server

import com.sun.net.httpserver.HttpExchange
import com.sun.net.httpserver.HttpServer
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.double
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import splice.core.topology.ServerBackup
import splice.core.util.EnvReader
import splice.core.util.LogSink
import splice.server.routes.ServerAnswer
import java.net.InetSocketAddress
import java.net.URI
import java.net.http.HttpClient
import java.net.http.HttpRequest
import java.net.http.HttpResponse
import java.nio.file.Files
import java.nio.file.Path
import java.security.MessageDigest
import java.util.HexFormat
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicBoolean
import javax.crypto.Mac
import javax.crypto.spec.SecretKeySpec

internal class ServerP3DurableStateTest {
    @TempDir lateinit var work: Path

    private val http = HttpClient.newHttpClient()
    private val clock = SetClock()
    private val rig = ServerRig(LogSink {}, clock)

    @AfterEach
    fun stop() {
        rig.close()
    }

    @Test
    fun `folder backup snapshots state and restores keys, people, budgets and audit on a fresh disk`() = runBlocking {
        val backupDir = Files.createDirectories(work.resolve("backups"))
        val stateA = work.resolve("disk-a")
        val config = rig.config.copy(
            admins = listOf("ops@team.example"),
            backup = ServerBackup(to = "file://$backupDir", every = "1h"),
        )
        val first = rig.open(stateA, listOf(StandInHead(1)), config)
        val opsKey = rig.keyFor("ops@team.example")
        val adaKey = rig.keyFor("ada@team.example")
        first.personApi.set("ada@team.example", buildJsonObject { put("team", "core") })
        first.books.budgetApi.set(
            buildJsonObject {
                put("scope", "team")
                put("name", "core")
                put("daily_usd", 40.0)
            },
        )

        val snap = send("POST", "/server/api/backup", "x-api-key" to opsKey)
        assertEquals(200, snap.statusCode(), snap.body())
        assertTrue(Files.isRegularFile(backupDir.resolve("splice-state/latest.json")))
        assertTrue(Files.isRegularFile(backupDir.resolve("splice-state/2026/11/15/12.json")))
        rig.close()

        val stateB = work.resolve("disk-b")
        val restored = rig.open(stateB, listOf(StandInHead(1)), config)
        assertEquals(200, send("GET", "/server/api/keys", "x-api-key" to opsKey).statusCode())
        assertEquals(200, send("GET", "/", "x-api-key" to adaKey).statusCode())
        val audit = (restored.audit.list() as ServerAnswer.Done).body.getValue("entries").jsonArray.map { row ->
            listOf("action", "target").map { row.jsonObject.getValue(it).jsonPrimitive.content }
        }
        val seeded = listOf(
            listOf("key.create", "ops@team.example"),
            listOf("key.create", "ada@team.example"),
            listOf("person.set", "ada@team.example"),
            listOf("budget.set", "team:core"),
        )
        assertEquals(seeded, audit)
        val budget = (restored.books.budgetApi.list() as ServerAnswer.Done).body.getValue("budgets").jsonArray.single()
        assertEquals("team", budget.jsonObject.getValue("scope").jsonPrimitive.content)
        assertEquals("core", budget.jsonObject.getValue("name").jsonPrimitive.content)
        assertEquals(40.0, budget.jsonObject.getValue("daily_usd").jsonPrimitive.double)
        // A person's settings are answered whole when one is set, so setting no cap reads back the team restored.
        val ada = restored.personApi.set("ada@team.example", buildJsonObject { put("rpm", 0) }) as ServerAnswer.Done
        assertEquals("core", ada.body.getValue("team").jsonPrimitive.content)
    }

    @Test
    fun `fresh disk fails closed when backup target is unreachable so server never starts empty over a backup`() {
        val missingBackup = work.resolve("unmounted-backup-volume")
        val freshDisk = work.resolve("fresh-disk")
        val config = rig.config.copy(backup = ServerBackup(to = "file://$missingBackup", every = "1h"))
        val failure = assertThrows(IllegalStateException::class.java) {
            rig.open(freshDisk, listOf(StandInHead(1)), config)
        }
        assertTrue("refusing to start empty" in failure.message.orEmpty(), failure.message)
    }

    @Test
    fun `s3 backup signs PUT and GET requests, restores on fresh disk, and fails closed on 500`() = runBlocking {
        val failReads = AtomicBoolean(false)
        val s3 = startMockS3(ConcurrentHashMap(), failReads)
        try {
            val env = EnvReader { name -> mapOf("BK_KEY" to "access-test", "BK_SECRET" to "secret-test")[name] }
            val config = rig.config.copy(
                admins = listOf("ops@team.example"),
                backup = ServerBackup(
                    to = "s3://team-state/prod",
                    endpoint = "http://127.0.0.1:${s3.address.port}",
                    region = "us-east-1",
                    pathStyle = true,
                    accessKeyEnv = "BK_KEY",
                    secretKeyEnv = "BK_SECRET",
                ),
            )
            rig.open(work.resolve("s3-disk-a"), listOf(StandInHead(1)), config, env = env)
            val opsKey = rig.keyFor("ops@team.example")
            val snap = send("POST", "/server/api/backup", "x-api-key" to opsKey)
            assertEquals(200, snap.statusCode(), snap.body())
            assertTrue(Json.parseToJsonElement(snap.body()).jsonObject["files"] != null)
            rig.close()

            failReads.set(true)
            assertThrows(IllegalStateException::class.java) {
                rig.open(work.resolve("s3-disk-broken"), listOf(StandInHead(1)), config, env = env)
            }

            failReads.set(false)
            rig.open(work.resolve("s3-disk-b"), listOf(StandInHead(1)), config, env = env)
            assertEquals(200, send("GET", "/server/api/keys", "x-api-key" to opsKey).statusCode())
        } finally {
            s3.stop(0)
        }
    }

    private fun startMockS3(objects: ConcurrentHashMap<String, ByteArray>, failReads: AtomicBoolean): HttpServer {
        val s3 = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
        s3.createContext("/") { ex -> handleS3(ex, objects, failReads.get()) }
        s3.start()
        return s3
    }

    private fun handleS3(ex: HttpExchange, objects: ConcurrentHashMap<String, ByteArray>, failReads: Boolean) {
        val key = ex.requestURI.path
        val body = ex.requestBody.readAllBytes()
        if (!signed(ex, body)) {
            ex.sendResponseHeaders(403, -1)
        } else if (ex.requestMethod == "PUT") {
            objects[key] = body
            ex.sendResponseHeaders(200, -1)
        } else if (ex.requestMethod == "GET") {
            respondS3Get(ex, objects[key], failReads)
        } else {
            ex.sendResponseHeaders(405, -1)
        }
        ex.close()
    }

    /** Whether [ex] carries the AWS Signature Version 4 of its own method, path, signed headers and [body], made with
     *  the test's secret at the test's clock. Worked out here from AWS's published steps, as a bucket checks one. */
    private fun signed(ex: HttpExchange, body: ByteArray): Boolean {
        val scope = "$SIGNED_DAY/us-east-1/s3/aws4_request"
        val shape = "AWS4-HMAC-SHA256 Credential=access-test/$scope, " +
            "SignedHeaders=([a-z0-9;-]+), Signature=([0-9a-f]{64})"
        val sent = ex.requestHeaders.getFirst("Authorization").orEmpty()
        val (names, signature) = Regex(shape).matchEntire(sent)?.destructured ?: return false
        val headers = names.split(';')
        val bodyHash = hex(MessageDigest.getInstance("SHA-256").digest(body))
        val stamped = headers.containsAll(listOf("host", "x-amz-content-sha256", "x-amz-date")) &&
            ex.requestHeaders.getFirst("x-amz-content-sha256") == bodyHash &&
            ex.requestHeaders.getFirst("x-amz-date") == SIGNED_AT
        val canonical = listOf(
            ex.requestMethod,
            ex.requestURI.rawPath,
            ex.requestURI.rawQuery.orEmpty(),
            headers.joinToString("") { "$it:${ex.requestHeaders.getFirst(it).orEmpty().trim()}\n" },
            names,
            bodyHash,
        ).joinToString("\n")
        val canonicalHash = hex(MessageDigest.getInstance("SHA-256").digest(canonical.toByteArray()))
        val toSign = "AWS4-HMAC-SHA256\n$SIGNED_AT\n$scope\n$canonicalHash"
        val signingKey = scope.split('/').fold("AWS4secret-test".toByteArray(), ::hmac)
        return stamped && hex(hmac(signingKey, toSign)) == signature
    }

    private fun hmac(key: ByteArray, text: String): ByteArray =
        Mac.getInstance("HmacSHA256").apply { init(SecretKeySpec(key, "HmacSHA256")) }.doFinal(text.toByteArray())

    private fun hex(bytes: ByteArray): String = HexFormat.of().formatHex(bytes)

    private fun respondS3Get(ex: HttpExchange, data: ByteArray?, failReads: Boolean) {
        when {
            failReads -> ex.sendResponseHeaders(500, -1)
            data == null -> {
                val missing = "<Error><Code>NoSuchKey</Code><Message>not found</Message></Error>".toByteArray()
                ex.sendResponseHeaders(404, missing.size.toLong())
                ex.responseBody.use { it.write(missing) }
            }
            else -> {
                ex.sendResponseHeaders(200, data.size.toLong())
                ex.responseBody.use { it.write(data) }
            }
        }
    }

    private fun send(method: String, path: String, vararg headers: Pair<String, String>): HttpResponse<String> {
        val builder = HttpRequest.newBuilder(URI("http://127.0.0.1:${rig.port}$path"))
        headers.forEach { (k, v) -> builder.header(k, v) }
        builder.method(method, HttpRequest.BodyPublishers.noBody())
        return http.send(builder.build(), HttpResponse.BodyHandlers.ofString())
    }
}

// The test's clock (SetClock) as a SigV4 request spells it: the day of its scope, and its `x-amz-date`.
private const val SIGNED_DAY = "20261115"
private const val SIGNED_AT = "20261115T120000Z"
