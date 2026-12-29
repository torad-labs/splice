// NEW: Dec 29, 2026 — quotaPollIntervalMs is a live setting, so it can change while a limits read is on its way. Each read
// here goes to a real endpoint on this machine and ends as an answer, wherever in it the setting moved.
package splice.usage.quota

import com.sun.net.httpserver.HttpServer
import io.ktor.client.HttpClient
import io.ktor.client.engine.java.Java
import kotlinx.coroutines.runBlocking
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Test
import splice.core.auth.AuthDescription
import splice.core.auth.AuthProvider
import splice.core.auth.Credentials
import splice.core.util.EnvReader
import java.net.InetSocketAddress

private const val USAGE = """{"five_hour":{"utilization":71.0},"seven_day":{"utilization":98.0}}"""

// The setting's floor, and the default it goes back to.
private const val SHORT_MS = 30_000L
private const val LONG_MS = 300_000L

// More looks at the setting than one poller takes for its first read.
private const val LOOKS = 12

class QuotaIntervalChangeTest {
    private val endpoint = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0).apply {
        createContext("/") { exchange ->
            exchange.use {
                val body = USAGE.toByteArray()
                it.sendResponseHeaders(200, body.size.toLong())
                it.responseBody.write(body)
            }
        }
        start()
    }

    private object SignedIn : AuthProvider {
        override suspend fun credentials(): Credentials = Credentials.Bearer("tok")
        override suspend fun describe(): AuthDescription = AuthDescription(true, "test")
    }

    @AfterEach
    fun stop() = endpoint.stop(0)

    @Test
    fun `a poll interval lengthened during a read does not lose the reading`() = runBlocking {
        HttpClient(Java).use { client ->
            val url = "http://127.0.0.1:${endpoint.address.port}/api/oauth/usage"
            val env = EnvReader { name -> url.takeIf { name == "CLAUDE_OAUTH_USAGE_URL" } }
            val probes = QuotaProbes(client, env = env)
            val probe = checkNotNull(probes.forHead("client", url, SignedIn, null, ClientUserAgent { null }))
            for (before in 1..LOOKS) {
                var looks = 0
                val interval = QuotaIntervalMs { if (looks++ < before) SHORT_MS else LONG_MS }
                val poller = QuotaPoller(this, "claude", probe, QuotaSnapshotSink { }, { }, QuotaCadence(interval))

                val week = checkNotNull(poller.probeNow()?.sevenDay)

                assertEquals(98.0, week.usedPercent, 1e-9, "the setting moved after look $before")
            }
        }
    }
}
