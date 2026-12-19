package splice.server.load

import io.ktor.server.application.ApplicationCallPipeline
import io.ktor.server.application.call
import io.ktor.server.application.serverConfig
import io.ktor.server.engine.connector
import io.ktor.server.engine.embeddedServer
import io.ktor.server.netty.Netty
import io.ktor.server.response.respondText
import io.netty.channel.ChannelPipeline
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import splice.core.topology.ServerLimits
import splice.http.RefusalVoice
import splice.http.listen.HttpListenerThreads
import splice.server.relay.HeadUpstreams
import splice.server.relay.UpstreamApi
import java.net.Socket
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

internal class AnswersInFlightWireTest {
    @Test
    fun `a child watched after retirement answers its accepted first request before closing`() = runTest {
        firstRequest(WatchOrder.AfterRetirement)
    }

    @Test
    fun `an accepted unread child survives the retirement sweep and answers before closing`() = runTest {
        firstRequest(WatchOrder.BeforeRetirement)
    }

    private suspend fun firstRequest(order: WatchOrder) {
        val load = ServerLoad(ServerLimits(busyRetryAfter = RETRY_AFTER), UpstreamApi(object : HeadUpstreams {}))
        val drain = DrainGate(load)
        val voice = RefusalVoice("")
        val child = AcceptedChild(load.answers, order)
        val server = embeddedServer(
            Netty,
            serverConfig {
                module {
                    intercept(ApplicationCallPipeline.Call) {
                        if (!drain.refused(call, voice)) call.respondText("still serving")
                    }
                }
            },
        ) {
            HttpListenerThreads.configure(this)
            connector {
                host = "127.0.0.1"
                port = 0
            }
            channelPipelineConfig = child::watch
        }.start(wait = false)
        try {
            val port = server.engine.resolvedConnectors().single().port
            Socket("127.0.0.1", port).use { socket ->
                socket.soTimeout = SOCKET_TIMEOUT_MS
                child.awaitAccepted()
                socket.getOutputStream().write("GET /turn HTTP/1.1\r\nHost: localhost\r\n\r\n".toByteArray())
                load.retire()
                load.answers.closeIdleConnections()
                child.resume()
                assertRetirementReply(socket.getInputStream().readAllBytes().decodeToString())
            }
        } finally {
            child.resume()
            server.stop(0, SOCKET_TIMEOUT_MS.toLong())
        }
    }

    private fun assertRetirementReply(wire: String) {
        val fields = wire.split("\r\n\r\n", limit = 2)
        val headers = fields.first().lines()
        assertTrue(headers.first().startsWith("HTTP/1.1 503 "), wire)
        assertTrue(headers.any { it.equals("Retry-After: $RETRY_AFTER", ignoreCase = true) }, wire)
        val reply = Json.parseToJsonElement(fields[1]).jsonObject
        assertEquals("error", reply.getValue("type").jsonPrimitive.content)
        val message = reply.getValue("error").jsonObject.getValue("message").jsonPrimitive.content
        assertTrue("this server is stopping" in message, message)
    }

    private enum class WatchOrder { BeforeRetirement, AfterRetirement }

    /** The callback runs on the accepted child's event loop, before its first read. */
    private class AcceptedChild(private val answers: AnswersInFlight, private val order: WatchOrder) {
        private val accepted = CountDownLatch(1)
        private val released = CountDownLatch(1)

        fun watch(pipeline: ChannelPipeline) {
            val channel = pipeline.channel()
            channel.config().isAutoRead = false
            if (order == WatchOrder.BeforeRetirement) answers.watch(pipeline)
            accepted.countDown()
            check(released.await(WAIT_SECONDS, TimeUnit.SECONDS)) { "test did not release the accepted child" }
            if (order == WatchOrder.AfterRetirement) answers.watch(pipeline)
            // Queue reads behind the sweep (or any close queued by the watcher), not against socket timing.
            channel.eventLoop().execute { channel.config().isAutoRead = true }
        }

        fun awaitAccepted() {
            assertTrue(accepted.await(WAIT_SECONDS, TimeUnit.SECONDS), "Netty did not accept the test connection")
        }

        fun resume() = released.countDown()
    }
}

private const val RETRY_AFTER = 7
private const val SOCKET_TIMEOUT_MS = 5_000
private const val WAIT_SECONDS = 5L
