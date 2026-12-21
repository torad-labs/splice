package splice.app.server

import com.sun.net.httpserver.HttpExchange
import com.sun.net.httpserver.HttpServer
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.cancel
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import splice.core.auth.AuthDescription
import splice.core.auth.AuthProvider
import splice.core.auth.Credentials
import splice.core.pool.UpstreamOffer
import splice.core.topology.AuthConfig
import splice.core.topology.Dialect
import splice.core.topology.ProviderConfig
import splice.core.topology.ServerProbe
import splice.core.topology.UpstreamConfig
import splice.dialect.chat.ChatReadinessProbe
import splice.server.pool.PoolReadiness
import splice.server.pool.UpstreamPools
import splice.upstream.Ticker
import java.net.InetSocketAddress
import java.util.concurrent.atomic.AtomicReference

internal class UpstreamRosterRefreshTest {
    @Test
    fun `a live member stays eligible after a fetch fails until it publishes an empty list`() = runBlocking {
        val fixture = RosterRefreshFixture()
        try {
            fixture.awaitSample()
            fixture.expectRoutable()

            fixture.reply(503, """{"error":"backend busy"}""")
            fixture.refresh()
            fixture.expectRoutable()

            fixture.reply(200, """{"data":[]}""")
            fixture.refresh()
            val shown = fixture.snapshot().members.single()
            assertTrue(shown.probe.ready)
            assertEquals(emptyList<String>(), shown.models?.map { it.id })
            assertEquals(UpstreamOffer.Unavailable, fixture.offer())
        } finally {
            fixture.close()
        }
    }
}

private class RosterRefreshFixture : AutoCloseable {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val sampled = Channel<Unit>(Channel.UNLIMITED)
    private val tick = Channel<Unit>()
    private val answer = AtomicReference(Reply(200, """{"data":[{"id":"pool-model"}]}"""))
    private val server = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0).apply {
        createContext("/health") { Reply(200, "{}").send(it) }
        createContext("/v1/models") { answer.get().send(it) }
        start()
    }
    private val pools = UpstreamPools(
        scope,
        log = {},
        ticker = Ticker { awaitCancellation() },
        modelTicker = Ticker {
            sampled.send(Unit)
            tick.receive()
            true
        },
    )
    private val pool = open()

    fun reply(status: Int, json: String) {
        answer.set(Reply(status, json))
    }

    suspend fun awaitSample() = withTimeout(10_000) { sampled.receive() }

    suspend fun refresh() {
        withTimeout(10_000) { tick.send(Unit) }
        awaitSample()
    }

    fun snapshot() = checkNotNull(pools.modelSnapshot("box"))

    fun offer(): UpstreamOffer = pool.offer(snapshot().candidates("pool-model"), preferred = null)

    fun expectRoutable() {
        val member = snapshot().members.single()
        assertTrue(member.probe.ready)
        assertEquals(listOf("pool-model"), member.models?.map { it.id })
        val held = offer() as UpstreamOffer.Held
        held.lease.release()
    }

    private fun open() = run {
        pools.configure(ServerProbe(), null, dynamic = setOf("box"))
        pools.update("box", listOf(UpstreamConfig("gpu", "http://127.0.0.1:${server.address.port}/v1")))
        val login = object : AuthProvider {
            override suspend fun credentials(): Credentials = Credentials.Bearer("fixture-key")

            override suspend fun describe(): AuthDescription = AuthDescription(true, "fixture")
        }
        val provider = ProviderConfig(dialect = Dialect.OPENAI_CHAT, auth = AuthConfig(kind = "api-key"))
        val readiness = PoolReadiness(ChatReadinessProbe("max_tokens"), login, emptyMap())
        checkNotNull(pools.of("box", provider, readiness) { emptyMap() })
    }

    override fun close() {
        scope.cancel()
        server.stop(0)
    }

    private data class Reply(val status: Int, val body: String) {
        fun send(exchange: HttpExchange) = exchange.use {
            val bytes = body.toByteArray()
            it.sendResponseHeaders(status, bytes.size.toLong())
            it.responseBody.write(bytes)
        }
    }
}
