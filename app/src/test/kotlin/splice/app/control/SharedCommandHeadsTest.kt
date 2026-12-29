// A by-name control route asked for a command three heads share answers a 409 whose sentence fits the three it names,
// over HTTP on a real control server.
package splice.app.control

import io.ktor.client.HttpClient
import io.ktor.client.engine.cio.CIO
import io.ktor.client.plugins.expectSuccess
import io.ktor.client.request.get
import io.ktor.client.request.header
import io.ktor.client.statement.bodyAsText
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import splice.core.auth.AuthDescription
import splice.core.auth.AuthProvider
import splice.core.head.Head
import splice.core.head.HeadHealth
import splice.diagnostics.logs.HeadLogSource
import splice.head.compact.CompactView
import splice.head.compact.HeadCompactSource
import splice.storage.config.ConfigService
import splice.storage.config.MgmtKey
import splice.storage.config.StatePaths
import splice.usage.quota.HeadUsageSource
import splice.usage.quota.RateLimitView
import splice.usage.quota.UsageView
import java.nio.file.Path

private const val COMMAND = "claude-shared"

class SharedCommandHeadsTest {
    /** A head keyed [name] that runs as [COMMAND]. */
    private fun sharing(name: String): ManagedHead = ManagedHead(
        head = object : Head {
            override val key = name
            override val label = COMMAND
            override val port = 0
            override suspend fun start() = Unit
            override suspend fun stop() = Unit
            override fun healthSnapshot() = HeadHealth(ok = true, running = true, port = 0, version = "synthetic")
        },
        auth = object : AuthProvider {
            override suspend fun credentials() = null
            override suspend fun describe() = AuthDescription(false, "synthetic", emptyMap())
        },
        sources = HeadSources(
            usage = object : HeadUsageSource {
                override fun snapshot() = UsageView(0L, 0, RateLimitView(0, 0, "0s"))
            },
            compact = object : HeadCompactSource {
                override fun summary(tailN: Int) = CompactView(0, emptyMap(), emptyList())
            },
            logs = object : HeadLogSource {
                override fun tail(lines: Int) = ""
                override fun path() = "synthetic.log"
            },
        ),
        usageWarning = UsageWarningSource { UsageWarning(warnPct = 80, warnTokens5h = 0) },
    )

    @Test
    fun `a command three heads share is answered with all three and no word for two`(@TempDir tmp: Path) {
        val paths = StatePaths(baseOverride = tmp.resolve("state"))
        val key = MgmtKey(paths)
        val heads = listOf("a", "b", "c").associateWith(::sharing)
        val control = controlServerWith(
            health = healthFor(heads),
            heads = heads,
            config = ConfigService(paths),
            auth = ControlAuth(mgmtKey = key, log = {}),
        )
        val client = HttpClient(CIO) { expectSuccess = false }
        try {
            runBlocking {
                control.start()
                val answer = client.get("http://127.0.0.1:${control.listeningPort}/api/logs/$COMMAND") {
                    header("Authorization", "Bearer ${key.get()}")
                }
                assertEquals(409, answer.status.value)
                val error = Json.parseToJsonElement(answer.bodyAsText()).jsonObject["error"]?.jsonPrimitive?.content
                assertEquals(
                    "ambiguous head '$COMMAND': heads a and b and c share that command; fix the topology",
                    error,
                )
            }
        } finally {
            client.close()
            control.stop()
        }
    }
}
