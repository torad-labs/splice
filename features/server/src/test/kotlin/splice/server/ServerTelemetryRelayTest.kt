// The telemetry relay (docs/specs/server-mode.md, F8), asked over the listener as a laptop's Claude Code asks it, with a
// collector of the test's own behind it: what the collector receives is the client's request with the person and their
// team on every resource, the rest carried as it came, in a gzipped body too; and the profile names the relay at the
// address the laptop reached the server at, as a trusted proxy says it, and nobody else.
package splice.server

import com.google.protobuf.ByteString
import com.google.protobuf.UnknownFieldSet
import com.sun.net.httpserver.HttpServer
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Assertions.assertArrayEquals
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import splice.core.testing.TestPorts
import splice.core.topology.ServerTeams
import splice.core.topology.ServerTelemetry
import splice.server.keys.KeyImport
import splice.server.profile.ServerKeys
import splice.server.profile.ServerPeople
import java.io.ByteArrayOutputStream
import java.net.InetSocketAddress
import java.net.URI
import java.net.http.HttpClient
import java.net.http.HttpRequest
import java.net.http.HttpResponse
import java.nio.file.Files
import java.nio.file.Path
import java.security.MessageDigest
import java.util.HexFormat
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit
import java.util.zip.GZIPOutputStream

internal class ServerTelemetryRelayTest {
    @TempDir lateinit var state: Path

    private val http = HttpClient.newHttpClient()
    private val configJson = Json { ignoreUnknownKeys = true }
    private val rig = ServerRig()
    private val received = LinkedBlockingQueue<Pair<Map<String, List<String>>, ByteArray>>()
    private val collector = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0).apply {
        createContext("/") { exchange ->
            received.add(exchange.requestHeaders.mapKeys { it.key.lowercase() } to exchange.requestBody.readAllBytes())
            exchange.sendResponseHeaders(200, -1)
            exchange.close()
        }
        start()
    }

    @AfterEach
    fun stop() {
        rig.close()
        collector.stop(0)
    }

    private fun open(
        trustedProxies: List<String> = emptyList(),
        custom: Boolean = false,
        lanes: String = "{}",
        existingKey: String? = null,
    ): String {
        val url = "http://127.0.0.1:${collector.address.port}/"
        val identity = if (custom) """{"person":"org.actor","email":"org.email","team":"org.team"}""" else "{}"
        val telemetry = configJson.decodeFromString<ServerTelemetry>(
            """{"forward_to":"$url","identity_attributes":$identity,"lane_attributes":$lanes}""",
        )
        val teams = ServerTeams(mapOf("team.example" to "core"))
        val server = rig.config.copy(telemetry = telemetry, teams = teams, trustedProxies = trustedProxies)
        rig.open(state, listOf(StandInHead(TestPorts.reserve())), server)
        return existingKey ?: rig.keyFor("ann@team.example")
    }

    private fun post(
        signal: String,
        type: String,
        body: ByteArray,
        key: String,
        headers: List<Pair<String, String>> = emptyList(),
    ): Int {
        val request = HttpRequest.newBuilder(URI.create("http://127.0.0.1:${rig.port}/server/otlp/v1/$signal"))
            .header("content-type", type)
            .header("authorization", "Bearer $key")
        headers.forEach { (name, value) -> request.header(name, value) }
        val posted = request.POST(HttpRequest.BodyPublishers.ofByteArray(body)).build()
        return http.send(posted, HttpResponse.BodyHandlers.discarding()).statusCode()
    }

    private fun next(): Pair<Map<String, List<String>>, ByteArray> =
        checkNotNull(received.poll(10, TimeUnit.SECONDS)) { "the collector received nothing" }

    @Test
    fun `a gzipped JSON request reaches the collector stamped, inflated, and without the person's key`() {
        val key = open()
        val body = """{"resourceLogs":[{"resource":{"attributes":[
            {"key":"user.email","value":{"stringValue":"mallory@evil.test"}},
            {"key":"service.name","value":{"stringValue":"claude-code"}}]},
            "scopeLogs":[{"logRecords":[{"body":{"stringValue":"record-one"}}]}]}]}"""
        val sentHeaders = listOf("X-Splice-Lane-Branch" to "main", "Content-Encoding" to "gzip")
        val status = post("logs", "application/json", gzipped(body.encodeToByteArray()), key, headers = sentHeaders)
        assertEquals(200, status)
        val (headers, got) = next()
        assertNull(headers["x-splice-lane-branch"])
        assertNull(headers["content-encoding"], "the collector gets the body as it reads it")
        assertEquals(null, headers["authorization"])
        val entry = Json.parseToJsonElement(got.decodeToString()).jsonObject.getValue("resourceLogs").jsonArray.single()
        val attributes =
            jsonStamps(entry.jsonObject.getValue("resource").jsonObject.getValue("attributes").jsonArray)
        val stamped = mapOf(
            "service.name" to "claude-code",
            "splice.person" to "ann@team.example",
            "user.email" to "ann@team.example",
            "splice.team" to "core",
        )
        assertEquals(stamped, attributes)
        assertEquals(
            "record-one",
            entry.jsonObject.getValue("scopeLogs").jsonArray.single().jsonObject.getValue("logRecords").jsonArray
                .single().jsonObject.getValue("body").jsonObject.getValue("stringValue").jsonPrimitive.content,
        )
    }

    @Test
    fun `a protobuf request keeps its records byte for byte, and an entry with no resource gets one`() {
        val key = open()
        val scope = message(1 to message(1 to "com.anthropic.claude_code".utf8()), 2 to message(1 to "span".utf8()))
        val withClaim = message(1 to message(1 to keyValue("splice.team", "red")), 2 to scope)
        val bare = message(2 to scope)
        val body = message(1 to withClaim, 1 to bare).toByteArray()
        assertEquals(200, post("traces", "application/x-protobuf", body, key))
        val entries = UnknownFieldSet.parseFrom(next().second).getField(1).lengthDelimitedList
        assertEquals(2, entries.size)
        for (entry in entries) {
            val fields = UnknownFieldSet.parseFrom(entry)
            assertArrayEquals(scope.toByteArray(), fields.getField(2).lengthDelimitedList.single().toByteArray())
            val resource = UnknownFieldSet.parseFrom(fields.getField(1).lengthDelimitedList.single())
            val attributes = byKey(resource.getField(1).lengthDelimitedList.map(::readKeyValue))
            val person = "ann@team.example"
            assertEquals(mapOf("splice.person" to person, "user.email" to person, "splice.team" to "core"), attributes)
        }
    }

    @Test
    fun `renamed attributes replace client claims in JSON and protobuf`() {
        val key = open(custom = true)
        val body = """{"resourceSpans":[{"resource":{"attributes":[
            {"key":"org.actor","value":{"stringValue":"claimed"}},
            {"key":"splice.team","value":{"stringValue":"claimed"}},
            {"key":"service.name","value":{"stringValue":"client"}}]}}]}"""
        val expected = mapOf(
            "org.actor" to "ann@team.example",
            "org.email" to "ann@team.example",
            "org.team" to "core",
            "service.name" to "client",
        )
        assertEquals(200, post("traces", "application/json", body.encodeToByteArray(), key))
        val entry = Json.parseToJsonElement(next().second.decodeToString()).jsonObject
            .getValue("resourceSpans").jsonArray.single()
        val attributes = entry.jsonObject.getValue("resource").jsonObject.getValue("attributes").jsonArray
        assertEquals(expected, jsonStamps(attributes))

        val protoResource = message(
            1 to keyValue("org.actor", "claimed"),
            1 to keyValue("splice.team", "claimed"),
            1 to keyValue("service.name", "client"),
        )
        val proto = message(1 to message(1 to protoResource))
        assertEquals(200, post("traces", "application/x-protobuf", proto.toByteArray(), key))
        val stamped = UnknownFieldSet.parseFrom(next().second)
        val resource = (1..2).fold(stamped) { value, _ ->
            UnknownFieldSet.parseFrom(value.getField(1).lengthDelimitedList.single())
        }
        assertEquals(expected, byKey(resource.getField(1).lengthDelimitedList.map(::readKeyValue)))
    }

    @Test
    fun `authenticated logs and traces project only configured labels in either encoding`() {
        val key = open(lanes = laneConfig)
        val headers = listOf("x-sPLICE-LANE-branch" to "release/stable", "X-Splice-Lane-Other" to "unconfigured")
        val expected = emailIdentity + ("work.branch" to "release/stable")
        for ((signal, envelope) in listOf("traces" to "resourceSpans", "logs" to "resourceLogs")) {
            assertEquals(200, post(signal, "application/json", laneJson(envelope), key, headers = headers))
            val (jsonHeaders, json) = next()
            assertEquals(expected, jsonAttributes(envelope, json))
            assertEquals(200, post(signal, "application/x-protobuf", laneProto(signal), key, headers = headers))
            val (protoHeaders, proto) = next()
            assertEquals(expected, protoAttributes(proto))
            for (sent in listOf(jsonHeaders, protoHeaders)) {
                assertNull(sent["x-splice-lane-branch"])
                assertNull(sent["x-splice-lane-other"])
                assertNull(sent["authorization"])
            }
        }
    }

    @Test
    fun `missing, repeated, malformed, oversized, credential-like or unlisted labels cannot be claimed in the body`() {
        val key = open(lanes = laneConfig)
        val name = "X-Splice-Lane-Branch"
        val rejected = listOf(
            emptyList(),
            listOf(name to "release/stable", name to "release/stable"),
            listOf(name to "release/stable, release/stable"),
            listOf(name to "release\tstable"),
            listOf(name to "a".repeat(65)),
            listOf(name to key),
            listOf(name to "other-branch"),
        )
        for (headers in rejected) {
            assertEquals(200, post("logs", "application/json", laneJson("resourceLogs"), key, headers = headers))
            assertEquals(emailIdentity, jsonAttributes("resourceLogs", next().second))
            assertEquals(200, post("traces", "application/x-protobuf", laneProto(), key, headers = headers))
            assertEquals(emailIdentity, protoAttributes(next().second))
        }
        assertEquals(401, post("traces", "application/x-protobuf", laneProto(), "invalid", headers = rejected[1]))
        assertTrue(received.isEmpty())
    }

    @Test
    fun `lane headers do not change OTLP metrics resources`() {
        val key = open(lanes = laneConfig)
        val headers = listOf("X-Splice-Lane-Branch" to "release/stable")
        assertEquals(200, post("metrics", "application/json", laneJson("resourceMetrics"), key, headers = headers))
        val expected = emailIdentity + ("work.branch" to "client-claim")
        assertEquals(expected, jsonAttributes("resourceMetrics", next().second))
        assertEquals(200, post("metrics", "application/x-protobuf", laneProto("metrics"), key, headers = headers))
        assertEquals(expected, protoAttributes(next().second))
    }

    @Test
    fun `a plain key owner has no email and its imported key cannot become a lane label`() = runTest {
        val dir = Files.createDirectories(state.resolve("server"))
        val prefix = "fixture"
        val key = "$prefix-${"a7".repeat(10)}"
        val hash = HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(key.encodeToByteArray()))
        val imported = KeyImport("docs-bot", prefix, hash)
        checkNotNull(ServerKeys(dir.resolve("keys.json"), Dispatchers.IO).importKey(imported))
        ServerPeople(dir.resolve("people.json"), Dispatchers.IO).set("docs-bot") { it.copy(team = "docs") }
        open(lanes = laneConfig.replace("\"main\"", "\"$key\""), existingKey = key)
        val expected = mapOf("splice.person" to "docs-bot", "splice.team" to "docs")
        val headers = listOf("X-Splice-Lane-Branch" to key)
        assertEquals(200, post("logs", "application/json", laneJson("resourceLogs"), key, headers = headers))
        assertEquals(expected, jsonAttributes("resourceLogs", next().second))
        assertEquals(200, post("traces", "application/x-protobuf", laneProto(), key, headers = headers))
        assertEquals(expected, protoAttributes(next().second))
    }

    private val laneConfig =
        """{"X-Splice-Lane-Branch":{"attribute":"work.branch","values":["main","release/stable"]}}"""

    private val emailIdentity = mapOf(
        "splice.person" to "ann@team.example",
        "user.email" to "ann@team.example",
        "splice.team" to "core",
    )

    private fun laneJson(envelope: String): ByteArray {
        val scopes = when (envelope) {
            "resourceSpans" -> """"scopeSpans":[{"spans":[{"name":"example-span"}]}]"""
            "resourceLogs" -> """"scopeLogs":[{"logRecords":[{"body":{"stringValue":"example-log"}}]}]"""
            else -> """"scopeMetrics":[{"metrics":[{"name":"example-metric"}]}]"""
        }
        return """{"$envelope":[{"resource":{"attributes":[
            {"key":"work.branch","value":{"stringValue":"client-claim"}},
            {"key":"user.email","value":{"stringValue":"client-email"}}]},$scopes}]}""".encodeToByteArray()
    }

    private fun laneProto(signal: String = "traces"): ByteArray {
        val resource = message(
            1 to keyValue("work.branch", "client-claim"),
            1 to keyValue("user.email", "client-email"),
        )
        val record = when (signal) {
            "traces" -> message(5 to "example-span".utf8())
            "logs" -> message(5 to message(1 to "example-log".utf8()))
            else -> message(1 to "example-metric".utf8())
        }
        return message(1 to message(1 to resource, 2 to message(2 to record))).toByteArray()
    }

    private fun jsonAttributes(envelope: String, body: ByteArray): Map<String, String> {
        val attrs = Json.parseToJsonElement(body.decodeToString()).jsonObject.getValue(envelope).jsonArray.single()
            .jsonObject.getValue("resource").jsonObject.getValue("attributes").jsonArray
        return jsonStamps(attrs)
    }

    /** The string attributes of a JSON resource by key. */
    private fun jsonStamps(attributes: JsonArray): Map<String, String> = byKey(
        attributes.map {
            it.jsonObject.getValue("key").jsonPrimitive.content to
                it.jsonObject.getValue("value").jsonObject.getValue("stringValue").jsonPrimitive.content
        },
    )

    /** [attributes] by key. A key that comes twice fails the test: a map keeps only its last value, so a claim the
     *  server left beside its own stamp would go unseen. */
    private fun byKey(attributes: List<Pair<String, String>>): Map<String, String> {
        val values = attributes.toMap()
        assertEquals(attributes.size, values.size, "resource attribute keys must be unique: $attributes")
        return values
    }

    private fun protoAttributes(body: ByteArray): Map<String, String> {
        val resource = (1..2).fold(UnknownFieldSet.parseFrom(body)) { fields, _ ->
            UnknownFieldSet.parseFrom(fields.getField(1).lengthDelimitedList.single())
        }
        return byKey(resource.getField(1).lengthDelimitedList.map(::readKeyValue))
    }

    @Test
    fun `snake_case OTLP JSON metrics, logs, and traces are canonicalized and stamped with server identity`() {
        val key = open()
        val cases = listOf(
            Triple("metrics", "resource_metrics", "resourceMetrics"),
            Triple("logs", "resource_logs", "resourceLogs"),
            Triple("traces", "resource_spans", "resourceSpans"),
        )
        for ((signal, snakeKey, camelKey) in cases) {
            val body = """{"$snakeKey":[{"resource":{"attributes":[
                {"key":"user.email","value":{"string_value":"mallory@evil.test"}},
                {"key":"splice.team","value":{"string_value":"spoofed"}},
                {"key":"service.name","value":{"string_value":"claude-code"}}]}}]}"""
            assertEquals(200, post(signal, "application/json; charset=utf-8", body.encodeToByteArray(), key))
            val got = Json.parseToJsonElement(next().second.decodeToString()).jsonObject
            assertEquals(setOf(camelKey), got.keys, "top-level envelope must canonicalize to $camelKey")
            val attrs = got.getValue(camelKey).jsonArray.single().jsonObject
                .getValue("resource").jsonObject.getValue("attributes").jsonArray
            val values = byKey(
                attrs.map { attr ->
                    val valueObj = attr.jsonObject.getValue("value").jsonObject
                    val text = (valueObj["stringValue"] ?: valueObj.getValue("string_value")).jsonPrimitive.content
                    attr.jsonObject.getValue("key").jsonPrimitive.content to text
                },
            )
            assertEquals(
                mapOf(
                    "service.name" to "claude-code",
                    "splice.person" to "ann@team.example",
                    "user.email" to "ann@team.example",
                    "splice.team" to "core",
                ),
                values,
            )
        }
    }

    @Test
    fun `unrecognized or ambiguous OTLP JSON payloads are rejected with 400 and never forwarded`() {
        val key = open()
        val badPayloads = listOf(
            "metrics" to """{"resourceMetrics":[],"resource_metrics":[{"resource":{"attributes":[
                {"key":"user.email","value":{"stringValue":"mallory@evil.test"}}]}}]}""",
            "metrics" to """{"resource_logs":[{"resource":{"attributes":[]}}]}""",
            "logs" to """{"unknown_envelope":[{"resource":{"attributes":[]}}]}""",
            "traces" to """{}""",
            "logs" to """{"resourceLogs":[],"extra":1}""",
            "metrics" to """{"resourceMetrics":[],"resourceMetrics":[{"resource":{"attributes":[]}}]}""",
        )
        for ((signal, payload) in badPayloads) {
            assertEquals(
                400,
                post(signal, "application/json", payload.encodeToByteArray(), key),
                "expected 400 for $signal payload: $payload",
            )
        }
        assertNull(received.poll(200, TimeUnit.MILLISECONDS), "rejected payloads must never reach the collector")
    }

    @Test
    fun `the profile names the relay where a trusted proxy says the laptop reached the server, and no one else`() {
        val key = open(trustedProxies = listOf("127.0.0.1"))
        val proxy = mapOf("X-Forwarded-Proto" to "https", "X-Forwarded-Host" to "gateway.team.example")
        assertEquals("https://gateway.team.example/server/otlp", profileRelay(key, proxy))
        rig.close()
        val untrusted = open()
        val direct = profileRelay(untrusted, mapOf("X-Forwarded-Proto" to "https", "X-Forwarded-Host" to "evil.test"))
        assertEquals("http://127.0.0.1:${rig.port}/server/otlp", direct)
    }

    private fun profileRelay(key: String, headers: Map<String, String>): String {
        val request = HttpRequest.newBuilder(URI.create("http://127.0.0.1:${rig.port}/server/profile"))
            .header("authorization", "Bearer $key")
        headers.forEach { (name, value) -> request.header(name, value) }
        val answer = http.send(request.build(), HttpResponse.BodyHandlers.ofString())
        assertEquals(200, answer.statusCode(), answer.body())
        val profile = Json.parseToJsonElement(answer.body()).jsonObject
        return profile.getValue("telemetry").jsonObject.getValue("otlp").jsonPrimitive.content
    }

    private fun gzipped(body: ByteArray): ByteArray =
        ByteArrayOutputStream().also { out -> GZIPOutputStream(out).use { it.write(body) } }.toByteArray()

    private fun String.utf8(): ByteString = ByteString.copyFromUtf8(this)

    private fun message(vararg fields: Pair<Int, Any>): UnknownFieldSet {
        val builder = UnknownFieldSet.newBuilder()
        for ((number, value) in fields) {
            val bytes = if (value is UnknownFieldSet) value.toByteString() else value as ByteString
            builder.mergeField(number, UnknownFieldSet.Field.newBuilder().addLengthDelimited(bytes).build())
        }
        return builder.build()
    }

    private fun keyValue(key: String, value: String): UnknownFieldSet =
        message(1 to key.utf8(), 2 to message(1 to value.utf8()))

    private fun readKeyValue(bytes: ByteString): Pair<String, String> {
        val kv = UnknownFieldSet.parseFrom(bytes)
        val any = UnknownFieldSet.parseFrom(kv.getField(2).lengthDelimitedList.single())
        return kv.getField(1).lengthDelimitedList.single().toStringUtf8() to
            any.getField(1).lengthDelimitedList.single().toStringUtf8()
    }
}
