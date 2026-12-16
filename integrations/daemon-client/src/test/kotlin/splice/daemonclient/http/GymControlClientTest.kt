package splice.daemonclient.http

import com.sun.net.httpserver.HttpExchange
import com.sun.net.httpserver.HttpHandler
import com.sun.net.httpserver.HttpServer
import org.junit.jupiter.api.Assertions.assertArrayEquals
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertInstanceOf
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import splice.core.turn.ToolSurfacePolicy
import splice.core.turn.ToolSurfacePolicyCodec
import java.net.InetSocketAddress
import java.net.ServerSocket
import java.util.concurrent.CompletableFuture
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.TimeoutException

private const val MANAGEMENT = "management_sentinel"
private const val NATIVE = "native_sentinel"
private const val ROOT = "/api/gym/requests/v1"
private const val EPISODES = "$ROOT/episodes"
private const val RUN = "00000000-0000-4000-8000-000000000001"
private const val EPISODE = "00000000-0000-4000-8000-000000000002"
private const val SESSION = "00000000-0000-4000-8000-000000000003"
private const val EPOCH = "00000000-0000-4000-8000-000000000004"
private const val STREAM = "$EPISODES/$EPISODE/stream"
private const val JSON = "application/json"
private const val NDJSON = "application/x-ndjson"
private const val PROOF = "ephemeral-proof-for-this-episode"
private const val SCHEMA = "splice.gym-requests.v1"
private const val RECEIPT = """{"schema":"$SCHEMA","run_id":"$RUN","episode_id":"$EPISODE",""" +
    """"producer_epoch":"$EPOCH","proof":"$PROOF","ingress":"native_chat","supported":true,"reason":null}"""
private const val CLOSED = """{"episode_id":"$EPISODE","status":"closed"}"""
private const val REVOKED = """{"episode_id":"$EPISODE","status":"revoked"}"""

// why: the server must eventually release even if a broken reader waits for EOF.
private const val HOLD_SECONDS = 10L

// why: exercise Gym's inclusive limit in bytes, not characters.
private const val MAX_LINE = 16_384

class GymControlClientTest {
    private val enrollment = GymEnrollRequest(
        GymEnrollIdentity(RUN, EPISODE, SESSION, "launch"),
        GymEnrollPrincipal("test-id", "José", "chat"),
        launcherPid = 120L,
        queueCapacity = 128,
    )

    @Test
    fun `a flushed record arrives before close and the terminal follows on the still live stream`() {
        val first = """{"kind":"request","label":"é"}"""
        val last = """{"kind":"terminal"}"""
        val seal = CountDownLatch(1)
        serving({ call ->
            when (call.requestURI.path) {
                STREAM -> {
                    assertEquals("GET", call.requestMethod)
                    assertEquals(NDJSON, call.requestHeaders.getFirst("Accept"))
                    call.responseHeaders.set("Content-Type", NDJSON)
                    call.sendResponseHeaders(200, 0)
                    call.responseBody.use { out ->
                        out.write("$first\n".encodeToByteArray())
                        out.flush()
                        if (seal.await(HOLD_SECONDS, TimeUnit.SECONDS)) out.write("$last\n".encodeToByteArray())
                    }
                }
                "$EPISODES/$EPISODE/close" -> {
                    assertEquals("POST", call.requestMethod)
                    assertEquals(-1, call.requestBody.read())
                    seal.countDown()
                    reply(call, 200, CLOSED)
                }
                else -> reply(call, 404, "{}")
            }
        }) { client ->
            stream(client).use { live ->
                checkLine(live, first)
                assertEquals(GymMutationReply.Ok(EPISODE, "closed"), client.closeEpisode(EPISODE))
                checkLine(live, last)
                assertEquals(GymStreamChunk.Eof, live.readNextLine())
            }
        }
    }

    @Test
    fun `the reader counts UTF-8 bytes including LF and preserves the original record`() {
        val atLimit = "a".repeat(MAX_LINE - 1) + "\n"
        val tooLong = "é".repeat(MAX_LINE / 2) + "\n"
        serving({ reply(it, 200, atLimit + tooLong) }) { client ->
            stream(client).use { live ->
                checkLine(live, atLimit.dropLast(1))
                assertInstanceOf(GymStreamChunk.ProtocolError::class.java, live.readNextLine())
            }
        }
    }

    @Test
    fun `invalid UTF-8 and a partial final line cannot become evidence or a clean EOF`() {
        serving({ it.sendResponseHeaders(200, -1) }) { client ->
            stream(client).use { assertEquals(GymStreamChunk.Eof, it.readNextLine()) }
        }
        val invalid = byteArrayOf(0xc3.toByte(), 0x28, '\n'.code.toByte())
        for (bytes in listOf(invalid, "partial".encodeToByteArray())) {
            serving({ call ->
                call.sendResponseHeaders(200, bytes.size.toLong())
                call.responseBody.use { it.write(bytes) }
            }) { client ->
                stream(client).use { live ->
                    assertInstanceOf(GymStreamChunk.ProtocolError::class.java, live.readNextLine())
                }
            }
        }
        serving({ call ->
            call.sendResponseHeaders(200, MAX_LINE.toLong())
            call.responseBody.write("partial".encodeToByteArray())
            call.responseBody.flush()
            call.close()
        }) { client ->
            stream(client).use { assertInstanceOf(GymStreamChunk.IoError::class.java, it.readNextLine()) }
        }
    }

    @Test
    fun `closing from another thread unblocks a reader while the server is silent`() {
        val release = CountDownLatch(1)
        serving({ call ->
            call.sendResponseHeaders(200, 0)
            call.responseBody.use { out ->
                out.flush()
                release.await(HOLD_SECONDS, TimeUnit.SECONDS)
            }
        }) { client ->
            stream(client).use { live ->
                val ready = CountDownLatch(1)
                val waiting = CompletableFuture.supplyAsync {
                    ready.countDown()
                    live.readNextLine()
                }
                try {
                    assertTrue(ready.await(2, TimeUnit.SECONDS))
                    assertThrows(TimeoutException::class.java) { waiting.get(100, TimeUnit.MILLISECONDS) }
                    live.close()
                    assertInstanceOf(GymStreamChunk.IoError::class.java, waiting.get(2, TimeUnit.SECONDS))
                } finally {
                    release.countDown()
                }
            }
        }
    }

    @Test
    fun `a slow close succeeds after the short control probe would have given up`() {
        val drained = CountDownLatch(1)
        serving({ call ->
            CompletableFuture.delayedExecutor(3_250, TimeUnit.MILLISECONDS).execute { drained.countDown() }
            if (drained.await(HOLD_SECONDS, TimeUnit.SECONDS)) reply(call, 200, CLOSED)
        }) { client ->
            assertEquals(GymMutationReply.Ok(EPISODE, "closed"), client.closeEpisode(EPISODE))
        }
    }

    @Test
    fun `enrollment sends one flat fixed length document and accepts supported and unsupported receipts`() {
        val expected = """{"run_id":"$RUN","episode_id":"$EPISODE","launcher_pid":120,"ingress":"native_chat",""" +
            """"session_id":"$SESSION","launch_owner":"launch","key_id":"test-id","person":"José",""" +
            """"command":"chat","queue_capacity":128}"""
        val length = expected.encodeToByteArray().size.toString()
        val receipt = GymEnrollReceipt(RUN, EPISODE, EPOCH, PROOF, "native_chat", null)
        val unsupported = RECEIPT.replace("true", "false").replace("null", """"server_off"""")
        val refused = receipt.copy(reason = "server_off")
        for ((wire, parsed) in listOf(RECEIPT to receipt, unsupported to refused)) {
            serving({ call ->
                assertEquals(EPISODES, call.requestURI.path)
                assertEquals("POST", call.requestMethod)
                assertEquals(JSON, call.requestHeaders.getFirst("Content-Type"))
                assertEquals(length, call.requestHeaders.getFirst("Content-Length"))
                assertEquals(expected, call.requestBody.readAllBytes().decodeToString())
                reply(call, 201, wire)
            }) { client ->
                val result = client.enroll(enrollment)
                val actual = assertInstanceOf(GymEnrollReply.Enrolled::class.java, result).receipt
                assertEquals(parsed, actual)
                assertEquals(SCHEMA, actual.schema)
                assertEquals(wire == RECEIPT, actual.supported)
                assertFalse(PROOF in result.toString())
            }
        }
    }

    @Test
    fun `enrollment pins the policy digest and cannot silently downgrade to the legacy schema`() {
        val policy = ToolSurfacePolicy(emptyList(), listOf("Write"))
        val request = enrollment.copy(toolPolicy = policy)
        val digest = ToolSurfacePolicyCodec.digest(policy)
        val receipt = RECEIPT.dropLast(1) + ""","tool_policy_digest":"$digest"}"""
        serving({ call ->
            val sent = call.requestBody.readAllBytes().decodeToString()
            assertTrue(""""tool_policy":{"allow_tools":[],"deny_tools":["Write"]""" in sent)
            reply(call, 201, receipt)
        }) { client ->
            val reply = assertInstanceOf(GymEnrollReply.Enrolled::class.java, client.enroll(request))
            assertEquals(digest, reply.receipt.toolPolicyDigest)
        }
        val unsupported = RECEIPT.replace("true", "false").replace("null", """"server_off"""")
        serving({ reply(it, 201, unsupported) }) { client ->
            val reply = assertInstanceOf(GymEnrollReply.Enrolled::class.java, client.enroll(request))
            assertEquals("server_off", reply.receipt.reason)
            assertEquals(null, reply.receipt.toolPolicyDigest)
        }
        val extra = receipt.dropLast(1) + ""","other":0}"""
        for (bad in listOf(RECEIPT, extra, receipt.replace(digest, "a".repeat(64)), receipt.replace(digest, "bad"))) {
            serving({ reply(it, 201, bad) }) { client ->
                assertInstanceOf(GymEnrollReply.Malformed::class.java, client.enroll(request))
            }
        }
        serving({ reply(it, 201, receipt) }) { client ->
            assertInstanceOf(GymEnrollReply.Malformed::class.java, client.enroll(enrollment))
        }
    }

    @Test
    fun `a receipt must be closed strictly typed and tied to the requested binding`() {
        val bad = listOf(
            RECEIPT.replace("}", ""","extra":true}"""),
            RECEIPT.replace(""","reason":null""", ""),
            RECEIPT.replace("true", """"true""""),
            RECEIPT.replace("true", "false"),
            RECEIPT.replace("}", ""","supported":true}"""),
            RECEIPT.replace(EPISODE, SESSION),
            RECEIPT.replace(EPOCH, "not-a-uuid"),
            RECEIPT.replace(PROOF, ""),
        )
        for (wire in bad) {
            serving({ reply(it, 201, wire) }) { client ->
                assertInstanceOf(GymEnrollReply.Malformed::class.java, client.enroll(enrollment))
            }
        }
    }

    @Test
    fun `a refused connection a cut receipt and a conflict are different enrollment outcomes`() {
        val port = ServerSocket().use {
            it.bind(InetSocketAddress("127.0.0.1", 0))
            it.localPort
        }
        GymControlClient(port, MANAGEMENT).use { client ->
            assertInstanceOf(GymEnrollReply.NotConnected::class.java, client.enroll(enrollment))
        }
        for (status in listOf(201, 409)) {
            serving({ call ->
                call.requestBody.readAllBytes()
                call.sendResponseHeaders(status, RECEIPT.length.toLong())
                call.responseBody.write('{'.code)
                call.responseBody.flush()
                call.close()
            }) { client ->
                val result = client.enroll(enrollment)
                if (status == 201) {
                    assertInstanceOf(GymEnrollReply.Uncertain::class.java, result)
                } else {
                    assertEquals(GymEnrollReply.Conflict(null), result)
                }
            }
        }
        serving({ reply(it, 409, """{"error":"binding_unavailable"}""") }) { client ->
            assertEquals(GymEnrollReply.Conflict("binding_unavailable"), client.enroll(enrollment))
        }
    }

    @Test
    fun `key verification keeps eligibility refusal and HTTP rejection distinct without reporting credentials`() {
        val eligible = """{"eligible":true,"key_id":"kid","person":"test","command":"chat"}"""
        serving({ call ->
            assertEquals("POST", call.requestMethod)
            assertEquals("$ROOT/native-key/verify", call.requestURI.path)
            assertEquals(JSON, call.requestHeaders.getFirst("Content-Type"))
            assertEquals(JSON, call.requestHeaders.getFirst("Accept"))
            assertEquals("""{"key":"$NATIVE","command":"chat"}""", call.requestBody.readAllBytes().decodeToString())
            reply(call, 200, eligible)
        }) { client ->
            assertEquals(GymKeyVerifyReply.Eligible("kid", "test", "chat"), client.verifyNativeKey(NATIVE, "chat"))
        }
        serving({ reply(it, 200, """{"eligible":false,"reason":"admin_key_forbidden"}""") }) { client ->
            assertEquals(GymKeyVerifyReply.Refused("admin_key_forbidden"), client.verifyNativeKey(NATIVE, "chat"))
        }
        serving({ reply(it, 401, """{"error":"unauthorized","detail":"$MANAGEMENT $NATIVE"}""") }) { client ->
            assertEquals(GymKeyVerifyReply.HttpError(401, "unauthorized"), client.verifyNativeKey(NATIVE, "chat"))
        }
        serving({ reply(it, 401, """{"error":"${NATIVE}_$MANAGEMENT"}""") }) { client ->
            assertEquals(GymKeyVerifyReply.HttpError(401, null), client.verifyNativeKey(NATIVE, "chat"))
        }
        serving({ reply(it, 200, """{"eligible":$NATIVE $MANAGEMENT""") }) { client ->
            val failure = client.verifyNativeKey(NATIVE, "chat")
            assertInstanceOf(GymKeyVerifyReply.TransportFailure::class.java, failure)
            assertFalse(MANAGEMENT in "$client $failure" || NATIVE in "$failure")
        }
    }

    @Test
    fun `mutations require a matching receipt and stream errors preserve status`() {
        serving({ call ->
            assertEquals("DELETE", call.requestMethod)
            assertEquals("$EPISODES/$EPISODE", call.requestURI.path)
            reply(call, 200, REVOKED)
        }) { client ->
            assertEquals(GymMutationReply.Ok(EPISODE, "revoked"), client.revokeEpisode(EPISODE))
        }
        for (wrong in listOf(REVOKED, CLOSED.replace(EPISODE, SESSION), CLOSED.replace("}", ""","extra":0}"""))) {
            serving({ reply(it, 200, wrong) }) { client ->
                assertInstanceOf(GymMutationReply.Malformed::class.java, client.closeEpisode(EPISODE))
            }
        }
        serving({ reply(it, 404, """{"error":"not_found"}""") }) { client ->
            assertEquals(GymMutationReply.NotFound, client.revokeEpisode(EPISODE))
            assertEquals(GymStreamOpenReply.Unavailable(404, "not_found"), client.openStream(EPISODE))
        }
        serving({ reply(it, 409, """{"error":"not_open"}""") }) { client ->
            assertEquals(GymMutationReply.Conflict("not_open"), client.closeEpisode(EPISODE))
        }
        serving({ reply(it, 401, """{"error":"unauthorized"}""") }) { client ->
            assertEquals(GymEnrollReply.Rejected(401, "unauthorized"), client.enroll(enrollment))
            assertEquals(GymMutationReply.Rejected(401, "unauthorized"), client.revokeEpisode(EPISODE))
            assertEquals(GymStreamOpenReply.Unavailable(401, "unauthorized"), client.openStream(EPISODE))
        }
    }

    @Test
    fun `an episode cannot escape its path and header rejection does not quote the bearer`() {
        val error = assertThrows(IllegalArgumentException::class.java) {
            GymControlClient(1, "$MANAGEMENT\r\n").use { it.openStream(EPISODE) }
        }
        assertFalse(MANAGEMENT in error.toString())
        GymControlClient(1, MANAGEMENT).use { client ->
            assertThrows(IllegalArgumentException::class.java) { client.openStream("../$EPISODE") }
            assertThrows(IllegalArgumentException::class.java) { client.closeEpisode("$EPISODE?x") }
            assertThrows(IllegalArgumentException::class.java) { client.revokeEpisode("$EPISODE/close") }
        }
    }

    private fun checkLine(stream: GymEventStream, expected: String) {
        val line = assertInstanceOf(GymStreamChunk.Line::class.java, stream.readNextLine())
        assertArrayEquals("$expected\n".encodeToByteArray(), line.rawBytesWithLf)
        assertEquals(expected, line.textWithoutLf)
    }

    private fun stream(client: GymControlClient): GymEventStream =
        assertInstanceOf(GymStreamOpenReply.Opened::class.java, client.openStream(EPISODE)).stream

    private fun reply(call: HttpExchange, status: Int, text: String) {
        val bytes = text.encodeToByteArray()
        call.sendResponseHeaders(status, bytes.size.toLong())
        call.responseBody.use { it.write(bytes) }
    }

    private inline fun serving(handler: HttpHandler, exercise: (GymControlClient) -> Unit) {
        Executors.newVirtualThreadPerTaskExecutor().use { executor ->
            val server = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
            server.executor = executor
            server.createContext(ROOT) { call ->
                call.use {
                    assertEquals("HTTP/1.1", it.protocol)
                    assertEquals("Bearer $MANAGEMENT", it.requestHeaders.getFirst("Authorization"))
                    handler.handle(it)
                }
            }
            server.start()
            try {
                GymControlClient(server.address.port, MANAGEMENT).use(exercise)
            } finally {
                server.stop(0)
            }
        }
    }
}
