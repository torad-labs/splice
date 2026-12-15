package splice.app.gym.supervisor

import com.sun.net.httpserver.HttpExchange
import com.sun.net.httpserver.HttpServer
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonObject
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import splice.app.control.mount.ConsoleKey
import splice.app.gym.text
import splice.core.util.EnvReader
import splice.daemonclient.MgmtKeyRead
import splice.lifecycle.gym.GymChildExit
import splice.lifecycle.gym.GymChildSpawnSpec
import splice.lifecycle.gym.GymEvidenceFile
import splice.lifecycle.gym.GymEvidenceFileResult
import splice.lifecycle.gym.GymFileWriteResult
import splice.lifecycle.gym.GymKeyFileResult
import splice.lifecycle.gym.GymNativeChild
import splice.lifecycle.gym.GymPacketRecvResult
import splice.lifecycle.gym.GymPacketSendResult
import splice.lifecycle.gym.GymPosixBridge
import splice.lifecycle.gym.GymSpawnResult
import splice.upstream.codemode.ProcessDispatchers
import java.net.InetSocketAddress
import java.nio.file.Path
import java.util.concurrent.CompletableFuture
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit

private const val MANAGEMENT = "fixture-management"
private const val KEY = "fixture-inference"
private const val IDENTITY = """"run_id":"aaaaaaaa-aaaa-4aaa-8aaa-aaaaaaaaaaaa",""" +
    """"episode_id":"bbbbbbbb-bbbb-4bbb-8bbb-bbbbbbbbbbbb""""
private const val EVIDENCE = """"schema":"splice.gym-requests.v1",$IDENTITY,""" +
    """"producer_epoch":"cccccccc-cccc-4ccc-8ccc-cccccccccccc""""
private const val FRAME = """"schema":"qgre.gym.splice-handoff.v1",$IDENTITY"""
private const val EVENT = """"event_id":"dddddddd-dddd-4ddd-8ddd-dddddddddddd","seq":1,"kind":"terminal""""
private const val COUNTS = """"last_seq":1,"request_count":0,"turn_count":0,"upstream_count":0"""
internal const val RUN_UUID = "aaaaaaaa-aaaa-4aaa-8aaa-aaaaaaaaaaaa"
internal const val EPISODE_UUID = "bbbbbbbb-bbbb-4bbb-8bbb-bbbbbbbbbbbb"

class GymSupervisorTest {
    @Test
    fun `private key refusal leaves no output and no child`() {
        for (secret in listOf(MANAGEMENT, ConsoleKey.Derivation.forMgmt(MANAGEMENT), "has space", "$KEY\n\n")) {
            val actor = LocalActor(secret)
            val result = actor.supervise(1)
            assertTrue(result.aborted)
            assertEquals(null, result.childExit)
            assertEquals(null, actor.evidence)
            assertFalse(secret in result.toString())
        }
    }

    @Test
    fun `only an eligible ordinary key can start the launch`() {
        val actor = LocalActor()
        val result = Endpoint("admin").run(actor)
        assertEquals("admin_key_forbidden", result.abortReason)
        assertEquals(null, actor.evidence)
        assertEquals(null, result.childExit)
    }

    @Test
    fun `grant starts a silent stream and finished preserves the exact record through EOF`() {
        val actor = LocalActor("$KEY\r\n")
        val server = Endpoint("complete")
        val result = server.run(actor)
        assertEquals(0, result.exitCode)
        assertEquals(setOf(EPISODE_UUID), result.completedEpisodes)
        assertEquals(server.line, actor.evidence)
        assertTrue("\"authorization\":\"$KEY\"" in actor.frames)
        assertFalse(MANAGEMENT in actor.frames)
    }

    @Test
    fun `unsupported probe seals and drains without credentials or a finished packet`() {
        val actor = LocalActor()
        val server = Endpoint("unsupported")
        val result = server.run(actor)
        assertEquals(0, result.exitCode)
        assertEquals(setOf(EPISODE_UUID), result.unsupportedEpisodes)
        assertEquals(server.line, actor.evidence)
        assertTrue("\"kind\":\"unsupported\"" in actor.frames)
        assertFalse("proof" in actor.frames || KEY in actor.frames || MANAGEMENT in actor.frames)
    }

    @Test
    fun `a conflicting binding never becomes a grant or a revocation`() {
        val actor = LocalActor()
        val endpoint = Endpoint("conflict")
        val result = endpoint.run(actor)
        assertEquals("binding_unavailable", result.abortReason)
        assertEquals("", actor.frames)
        assertTrue(result.revokedEpisodes.isEmpty())
        assertTrue(endpoint.deleted.isEmpty())
    }

    @Test
    fun `a changed producer epoch revokes both enrollments but only grants the first`() {
        val second = "ffffffff-ffff-4fff-8fff-ffffffffffff"
        val ready = """{$FRAME,"kind":"ready","ordinal":1}""".replace(EPISODE_UUID, second)
        val actor = LocalActor(afterGrant = ready)
        val endpoint = Endpoint("epoch-change")
        val result = endpoint.run(actor)
        assertEquals("producer_epoch_changed", result.abortReason)
        assertEquals(setOf(EPISODE_UUID, second), endpoint.deleted)
        assertEquals(endpoint.deleted, result.revokedEpisodes)
        assertFalse(second in actor.frames)
    }

    @Test
    fun `an unsealed stream wakes a child still waiting for inference and cancels its grant`() {
        val endpoint = Endpoint("disconnect")
        val actor = LocalActor(disconnect = endpoint.body)
        val result = endpoint.run(actor)
        assertEquals("stream_eof_without_terminal", result.abortReason)
        assertTrue("\"kind\":\"cancel\"" in actor.frames)
        assertEquals("", actor.evidence)
    }

    @Test
    fun `child EOF revokes its grant and does not write a synthetic terminal`() {
        val actor = LocalActor(afterGrant = null)
        val result = Endpoint("complete").run(actor)
        assertEquals("child_closed_with_active_episodes", result.abortReason)
        assertEquals(setOf(EPISODE_UUID), result.revokedEpisodes)
        assertEquals("", actor.evidence)
        assertEquals(1, result.exitCode)
    }
}

/** Stand in for Linux only. The HTTP exchange and supervisor are real on every test host. */
private class LocalActor(
    private val secret: String = KEY,
    private val afterGrant: String? = """{$FRAME,"kind":"finished"}""",
    private val disconnect: CompletableFuture<String>? = null,
) : GymPosixBridge, GymNativeChild, GymEvidenceFile {
    private val woken = CompletableFuture<Unit>()
    override val pid = 1L
    var evidence: String? = null
    var frames = ""
    private val ready = """{$FRAME,"kind":"ready","ordinal":0}"""
    private var next: GymPacketRecvResult = GymPacketRecvResult.Packet(ready.encodeToByteArray())

    fun supervise(port: Int): GymSupervisorResult = runBlocking {
        val supervisor = GymSupervisor(
            port,
            this@LocalActor,
            EnvReader { null },
            ProcessDispatchers().io(),
            MgmtKeyRead.Present(MANAGEMENT),
        )
        val args = listOf("run-model", "--splice-correlation", "--decision-events", "events")
        val config = GymSupervisorConfig(
            "http://127.0.0.1:3100",
            "chat",
            Path.of("key"),
            Path.of("out"),
            GymSupervisorScope.BoundedCount(RUN_UUID, 2),
            GymChildCommand("/fixture", args),
        )
        supervisor.run(config)
    }

    override fun readPrivateKeyFile(path: Path) = GymKeyFileResult.Read(secret.encodeToByteArray())

    override fun openPrivateEvidenceFile(path: Path): GymEvidenceFileResult {
        evidence = ""
        return GymEvidenceFileResult.Opened(this)
    }

    override fun spawnWithFd5(spec: GymChildSpawnSpec) = GymSpawnResult.Started(this)

    override fun recvPacket(): GymPacketRecvResult {
        if (next == GymPacketRecvResult.Eof && disconnect != null) {
            disconnect.complete("")
            woken.get(10, TimeUnit.SECONDS)
            return GymPacketRecvResult.Woken
        }
        return next.also { next = GymPacketRecvResult.Eof }
    }

    override fun sendPacket(data: ByteArray): GymPacketSendResult {
        val frame = data.decodeToString()
        frames += frame
        if (disconnect == null && "\"grant\"" in frame) {
            afterGrant?.let { next = GymPacketRecvResult.Packet(it.encodeToByteArray()) }
        }
        return GymPacketSendResult.Sent
    }

    override fun writeLine(line: String): GymFileWriteResult {
        evidence = evidence.orEmpty() + line + "\n"
        return GymFileWriteResult.Success
    }

    override fun sync() = GymFileWriteResult.Success
    override fun wake() = woken.complete(Unit)
    override fun signalTerm() = true
    override fun signalKill() = true
    override fun tryWaitExit() = GymChildExit.Exited(0)
    override fun waitExit(timeoutMs: Long) = tryWaitExit()
    override fun closeSocket() = Unit
    override fun close() = Unit
}

private fun Endpoint.run(actor: LocalActor): GymSupervisorResult = run { actor.supervise(it) }

internal class Endpoint(private val coverage: String) {
    val deleted = ConcurrentHashMap.newKeySet<String>()
    val body = CompletableFuture<String>()
    val line = """{ $EVIDENCE, $EVENT, "coverage":"$coverage", $COUNTS }""" + "\n"

    fun <T> run(test: (Int) -> T): T = Executors.newVirtualThreadPerTaskExecutor().use { executor ->
        val http = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
        http.executor = executor
        http.createContext("/api/gym/requests/v1/") { it.use(::serve) }
        http.start()
        try {
            test(http.address.port)
        } finally {
            body.complete("")
            http.stop(0)
        }
    }

    private fun status(part: String): Int = when {
        part != "episodes" -> 200
        coverage == "conflict" -> 409
        else -> 201
    }

    private fun receipt(call: HttpExchange): String {
        val support = if (coverage == "unsupported") """false,"reason":"unavailable"""" else """true,"reason":null"""
        val request = Json.parseToJsonElement(call.requestBody.bufferedReader().readText()).jsonObject
        val id = request.text("episode_id")
        val header = if (coverage == "epoch-change" && id != EPISODE_UUID) {
            EVIDENCE.replace("cccccccc-", "eeeeeeee-").replace(EPISODE_UUID, id)
        } else {
            EVIDENCE
        }
        return """{$header,"proof":"secret-proof","ingress":"native_chat","supported":$support}"""
    }

    private fun serve(call: HttpExchange) {
        val part = call.requestURI.path.substringAfterLast('/')
        call.sendResponseHeaders(status(part), 0)
        val reply = when (part) {
            "verify" -> if (coverage == "admin") {
                """{"eligible":false,"reason":"admin_key_forbidden"}"""
            } else {
                """{"eligible":true,"key_id":"kid","person":"person","command":"chat"}"""
            }
            "episodes" -> receipt(call)
            "stream" -> {
                call.responseBody.flush()
                body.get(10, TimeUnit.SECONDS)
            }
            "close" -> {
                body.complete(line)
                """{"episode_id":"$EPISODE_UUID","status":"closed"}"""
            }
            else -> {
                check(call.requestMethod == "DELETE")
                deleted.add(part)
                if (part == EPISODE_UUID) body.complete("")
                """{"episode_id":"$part","status":"revoked"}"""
            }
        }
        call.responseBody.write(reply.encodeToByteArray())
    }
}
