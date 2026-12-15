package splice.app.models

import com.sun.net.httpserver.HttpServer
import kotlinx.coroutines.runBlocking
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Test
import splice.app.provider.local.JdkHealthHttp
import splice.app.provider.tls.ProviderTrust
import splice.app.server.PoolReadiness
import splice.core.auth.AuthDescription
import splice.core.auth.AuthProvider
import splice.core.auth.Credentials
import splice.core.topology.AuthConfig
import splice.core.topology.Dialect
import splice.core.topology.ProviderConfig
import splice.core.topology.UpstreamConfig
import splice.dialect.chat.ChatReadinessProbe
import splice.models.list.ModelList
import java.net.InetSocketAddress

internal class UpstreamModelProbeTest {
    @Test
    fun `pool model listing keeps the same bearer identity as readiness`() = runBlocking {
        servesModels(
            Dialect.OPENAI_CHAT,
            Credentials.Bearer("pool-key"),
            "authorization",
            "Bearer pool-key",
        )
    }

    @Test
    fun `pool model listing keeps the same x-api-key identity as readiness`() = runBlocking {
        servesModels(
            Dialect.ANTHROPIC_PASSTHROUGH,
            Credentials.ApiKey("pool-key", header = "X-API-Key", prefix = ""),
            "x-api-key",
            "pool-key",
        )
    }

    /** Anthropic's list as it answers: newest first, each model under its dated ID, and 20 rows unless asked for
     *  more. The oldest of these 21 is claude-haiku-4-5-20251001. */
    @Test
    fun `an anthropic member list is read as discovery reads it, past 20 models and under undated names`() =
        runBlocking {
            val provider = ProviderConfig(
                dialect = Dialect.ANTHROPIC_PASSTHROUGH,
                auth = AuthConfig(kind = "api-key", env = "FIXTURE_KEY"),
            )
            val auth = object : AuthProvider {
                override suspend fun credentials(): Credentials =
                    Credentials.ApiKey("pool-key", header = "x-api-key", prefix = "")

                override suspend fun describe(): AuthDescription = AuthDescription(true, "fixture")
            }
            val readiness = PoolReadiness(ChatReadinessProbe("max_tokens"), auth, provider.staticHeaders)
            val rows = List(20) { n -> "claude-newer-${n + 1}-20261101" } + "claude-haiku-4-5-20251001"
            val server = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
            server.createContext("/v1/models") { exchange ->
                exchange.use {
                    val all = it.requestURI.query.orEmpty().contains("limit=1000")
                    val page = (if (all) rows else rows.take(20)).joinToString(",") { id -> """{"id":"$id"}""" }
                    val body = """{"data":[$page],"has_more":${!all}}""".toByteArray()
                    it.sendResponseHeaders(200, body.size.toLong())
                    it.responseBody.write(body)
                }
            }
            server.start()
            try {
                val trust = ProviderTrust {}.manager("fixture", null, null)
                val probe = UpstreamModelProbe(provider, readiness, trust, ::JdkHealthHttp, singleUrl = false)
                val member = UpstreamConfig("fixture", "http://127.0.0.1:${server.address.port}")
                val listed = ModelList.discoveryModels(checkNotNull(probe.sample(probe.url(member))))
                val haiku = listed.single { it.id == "claude-haiku-4-5-20251001" }
                assertEquals(listOf("claude-haiku-4-5"), haiku.aliases)
            } finally {
                server.stop(0)
            }
        }

    private suspend fun servesModels(dialect: Dialect, credential: Credentials, header: String, value: String) {
        val provider = ProviderConfig(
            dialect = dialect,
            auth = AuthConfig(kind = "api-key", env = "FIXTURE_KEY"),
            extraHeaders = mapOf(header to "different-identity", "x-tenant" to "blue"),
        )
        val auth = object : AuthProvider {
            override suspend fun credentials(): Credentials = credential

            override suspend fun describe(): AuthDescription = AuthDescription(true, "fixture")
        }
        val readiness = PoolReadiness(ChatReadinessProbe("max_tokens"), auth, provider.staticHeaders)
        val server = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
        server.createContext("/v1/models") { exchange ->
            exchange.use {
                val tenant = it.requestHeaders.getFirst("x-tenant")
                val model = when {
                    tenant != "blue" -> "wrong-tenant"
                    it.requestHeaders[header] == listOf(value) -> "pool-model"
                    else -> "other-identity-model"
                }
                val body = """{"data":[{"id":"$model"}]}""".toByteArray()
                it.sendResponseHeaders(200, body.size.toLong())
                it.responseBody.write(body)
            }
        }
        server.start()
        try {
            val trust = ProviderTrust {}.manager("fixture", null, null)
            val probe = UpstreamModelProbe(provider, readiness, trust, ::JdkHealthHttp, singleUrl = false)
            val base = "http://127.0.0.1:${server.address.port}"
            val url = if (dialect == Dialect.ANTHROPIC_PASSTHROUGH) base else "$base/v1"
            val member = UpstreamConfig("fixture", url)
            assertEquals(listOf("pool-model"), probe.sample(probe.url(member))?.map { it.id })
        } finally {
            server.stop(0)
        }
    }
}
