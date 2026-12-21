package splice.server.pool

import com.sun.net.httpserver.HttpServer
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.withTimeout
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import splice.core.auth.AuthDescription
import splice.core.auth.AuthProvider
import splice.core.auth.Credentials
import splice.core.topology.AuthConfig
import splice.core.topology.Dialect
import splice.core.topology.ProviderConfig
import splice.core.topology.ServerProbe
import splice.core.topology.ServerUpstreamSource
import splice.core.topology.UpstreamConfig
import splice.core.util.LogSink
import splice.dialect.chat.ChatReadinessProbe
import splice.upstream.Ticker
import splice.upstream.transport.HealthHttp
import splice.upstream.transport.LocalHttp
import splice.upstream.transport.LocalHttpReply
import java.net.InetSocketAddress
import java.nio.file.Files
import java.nio.file.Path
import java.util.concurrent.CountDownLatch
import java.util.concurrent.atomic.AtomicReference

@OptIn(ExperimentalCoroutinesApi::class)
class UpstreamDirectorySourceTest {
    @TempDir
    private lateinit var dir: Path

    private val dynamicBox = ProviderConfig(
        dialect = Dialect.OPENAI_CHAT,
        auth = AuthConfig(kind = "api-key", env = "BOX_KEY"),
        healthSeconds = 2,
    )

    private val ready = PoolReadiness(
        ChatReadinessProbe("max_tokens"),
        object : AuthProvider {
            override suspend fun credentials(): Credentials? = null

            override suspend fun describe(): AuthDescription = AuthDescription(false, "api-key")
        },
        emptyMap(),
    )

    @Test
    fun `file source reloads on change without restart and preserves last-known-good servers on parse failure`() =
        runTest {
            val logged = mutableListOf<String>()
            val pools = UpstreamPools(
                scope = backgroundScope,
                log = LogSink { logged += it },
                dispatcher = UnconfinedTestDispatcher(testScheduler),
                ticker = Ticker { false },
                http = { _, _ -> HealthHttp { LocalHttp { _, _, _ -> LocalHttpReply(200, "{}") } } },
            )
            pools.configure(ServerProbe(), dir, dynamic = setOf("box"))
            val pool = checkNotNull(pools.of("box", dynamicBox, ready) { emptyMap() })

            val file = dir.resolve("upstreams.json")
            Files.writeString(file, """[{"name":"gpu-1","url":"http://10.0.0.21:8080/v1"}]""")
            val ticks = Channel<Boolean>(Channel.UNLIMITED)
            val poll = UpstreamDirectoryPoll(
                provider = "box",
                config = ServerUpstreamSource(file = "upstreams.json", everySeconds = 2),
                configDir = dir,
                pools = pools,
                log = LogSink { logged += it },
                ticker = Ticker { ticks.receive() },
                dispatcher = UnconfinedTestDispatcher(testScheduler),
            )
            poll.open()
            try {
                assertEquals(listOf(UpstreamConfig("gpu-1", "http://10.0.0.21:8080/v1")), pool.upstreams)

                // Corrupt write mid-flight keeps the last-known-good server list and logs once.
                Files.writeString(file, "{broken json")
                ticks.send(true)
                ticks.send(true)
                assertEquals(listOf(UpstreamConfig("gpu-1", "http://10.0.0.21:8080/v1")), pool.upstreams)
                assertEquals(1, logged.count { "upstream source failed" in it }, "same error should log once: $logged")

                // Updated address under the same name applies live and logs recovery.
                Files.writeString(
                    file,
                    """{"upstreams":[{"name":"gpu-1","url":"http://10.0.0.99:8080/v1"}]}""",
                )
                ticks.send(true)
                assertEquals(listOf(UpstreamConfig("gpu-1", "http://10.0.0.99:8080/v1")), pool.upstreams)
                assertTrue(logged.any { "upstream source recovered" in it }, logged.toString())

                // Identical content produces no extra update log line.
                val countBefore = logged.size
                ticks.send(true)
                assertEquals(countBefore, logged.size)

                // Empty list is valid and clears the pool cleanly.
                Files.writeString(file, "[]")
                ticks.send(true)
                assertEquals(emptyList<UpstreamConfig>(), pool.upstreams)
                ticks.send(false)
            } finally {
                poll.close()
            }
        }

    @Test
    fun `url source reloads JSON dynamically and rejects HTTP errors`() = runBlocking {
        val payload = AtomicReference("""[{"name":"gpu-1","url":"http://10.0.0.21:8080/v1"}]""")
        val server = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
        server.createContext("/upstreams") { call ->
            call.use {
                val bytes = payload.get().toByteArray()
                call.sendResponseHeaders(200, bytes.size.toLong())
                call.responseBody.write(bytes)
            }
        }
        server.createContext("/error") { call -> call.use { call.sendResponseHeaders(503, -1) } }
        server.start()
        try {
            val base = "http://127.0.0.1:${server.address.port}"
            val ok = UpstreamDirectorySource(ServerUpstreamSource(url = "$base/upstreams"), dir)
            try {
                assertEquals(payload.get(), ok.read())
                payload.set("""{"upstreams":[{"name":"gpu-1","url":"http://10.0.0.30:8080/v1"}]}""")
                assertEquals(payload.get(), ok.read())
            } finally {
                ok.close()
            }

            val err = UpstreamDirectorySource(ServerUpstreamSource(url = "$base/error"), dir)
            try {
                val failure = runCatching { err.read() }.exceptionOrNull()
                assertEquals("upstreams URL returned HTTP 503", err.diagnosis(checkNotNull(failure)))
            } finally {
                err.close()
            }
        } finally {
            server.stop(0)
        }
    }

    @Test
    fun `url source rejects oversized responses without waiting for the body to end`() = runBlocking {
        val finishOversized = CountDownLatch(1)
        val server = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
        server.createContext("/huge") { call ->
            call.use {
                call.sendResponseHeaders(200, 0)
                call.responseBody.write(ByteArray(80_000) { 'x'.code.toByte() })
                call.responseBody.flush()
                finishOversized.await()
            }
        }
        server.start()
        try {
            val huge = UpstreamDirectorySource(
                ServerUpstreamSource(url = "http://127.0.0.1:${server.address.port}/huge"),
                dir,
            )
            try {
                val failure = withTimeout(10_000) { runCatching { huge.read() }.exceptionOrNull() }
                assertEquals("upstreams output is too large", huge.diagnosis(checkNotNull(failure)))
            } finally {
                huge.close()
            }
        } finally {
            finishOversized.countDown()
            server.stop(0)
        }
    }

    @Test
    fun `command source reads stdout with cleared env and rejects non-zero exit`() = runBlocking {
        val output = """[{"name":"gpu-1","url":"http://10.0.0.21:8080/v1"}]"""
        val ok = UpstreamDirectorySource(
            ServerUpstreamSource(command = listOf("/usr/bin/printf", "%s", output)),
            dir,
        )
        assertEquals(output, ok.read())

        val clearedEnv = UpstreamDirectorySource(
            ServerUpstreamSource(command = listOf("/usr/bin/env")),
            dir,
        )
        assertEquals("", clearedEnv.read(), "command must run with cleared environment")

        val bad = UpstreamDirectorySource(
            ServerUpstreamSource(command = listOf("/bin/sh", "-c", "printf '[]'; exit 4")),
            dir,
        )
        val failure = runCatching { bad.read() }.exceptionOrNull()
        assertEquals("upstreams command exited 4", bad.diagnosis(checkNotNull(failure)))
    }

    @Test
    fun `poll open runs one immediate read before waiting for the first tick`() = runBlocking {
        val file = dir.resolve("u.json")
        Files.writeString(file, """[{"name":"gpu-1","url":"http://10.0.0.21:8080/v1"}]""")
        val firstDone = CompletableDeferred<Unit>()
        val scope = kotlinx.coroutines.CoroutineScope(kotlinx.coroutines.SupervisorJob())
        val pools = UpstreamPools(
            scope = scope,
            log = LogSink { },
            ticker = Ticker { false },
            http = { _, _ -> HealthHttp { LocalHttp { _, _, _ -> LocalHttpReply(200, "{}") } } },
        )
        pools.configure(ServerProbe(), dir, dynamic = setOf("box"))
        val pool = checkNotNull(pools.of("box", dynamicBox, ready) { emptyMap() })
        val poll = UpstreamDirectoryPoll(
            provider = "box",
            config = ServerUpstreamSource(file = "u.json", everySeconds = 60),
            configDir = dir,
            pools = pools,
            log = LogSink { },
            ticker = Ticker {
                firstDone.complete(Unit)
                false
            },
        )
        poll.open()
        try {
            withTimeout(10_000) { firstDone.await() }
            assertEquals(listOf(UpstreamConfig("gpu-1", "http://10.0.0.21:8080/v1")), pool.upstreams)
        } finally {
            poll.close()
            scope.coroutineContext[kotlinx.coroutines.Job]?.cancel()
        }
    }
}
