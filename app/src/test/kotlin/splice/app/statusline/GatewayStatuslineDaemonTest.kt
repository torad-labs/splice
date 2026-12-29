// A head's command starts its session on the Splice gateway, whose turns run on the head's provider, while the session's
// status line still names the head. One real daemon, asked the way Claude Code's status-line command asks: the line of a
// head reads the turns its provider ran for the session, whether or not the head and the provider share a name.
package splice.app.statusline

import io.ktor.client.HttpClient
import io.ktor.client.engine.cio.CIO
import io.ktor.client.request.header
import io.ktor.client.request.post
import io.ktor.client.request.setBody
import io.ktor.client.statement.bodyAsText
import kotlinx.coroutines.async
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonObject
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.CsvSource
import splice.app.Daemon
import splice.app.desktop.Format
import splice.app.desktop.FormatProvider
import splice.app.desktop.chatProviderToml
import splice.core.auth.RefreshAttempt
import splice.core.client.CLIENT_WALL_HEADER
import splice.core.testing.TestPorts
import splice.head.awaitListening
import splice.storage.config.FileHeldKey
import splice.storage.config.MgmtKey
import splice.storage.config.StatePaths
import splice.topology.TopologyLoader
import java.nio.file.Path
import java.util.concurrent.CopyOnWriteArrayList
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.seconds

class GatewayStatuslineDaemonTest {
    private val client = HttpClient(CIO)
    private val logged = CopyOnWriteArrayList<String>()
    private val controlPort = TestPorts.reserve()
    private val aliasPort = TestPorts.reserve()
    private val acme = FormatProvider(Format.CHAT, "acme-1", "acme-ok")
    private val solo = FormatProvider(Format.CHAT, "solo-1", "solo-ok")

    @TempDir
    lateinit var tmp: Path

    private val statePaths by lazy { StatePaths(baseOverride = tmp.resolve("state")) }
    private val management by lazy { MgmtKey(statePaths).get() }
    private val gateway by lazy { FileHeldKey(statePaths.terminalKeyFile, "splice-terminal-", "claude", "", {}).get() }

    @AfterEach
    fun stop() {
        acme.stop()
        solo.stop()
        client.close()
    }

    @ParameterizedTest(name = "head {0}")
    @CsvSource("solo,claude-solo--solo-1", "claude-acme,claude-acme--acme-1")
    fun `a gateway turn waiting on a usage limit leads its session's status line`(head: String, model: String) =
        running {
            listOf(acme, solo).forEach {
                it.retryAfter = "60"
                it.refusing = 429 to """{"error":{"message":"usage limit","type":"rate_limit_error"}}"""
            }
            coroutineScope {
                val turn = async { gatewayTurn(model, stream = true) }
                val line = lineOnce(head, model) { WAITING in it }
                assertTrue(line.startsWith("⏸ $WAITING"), "the wait comes first: $line")
                assertFalse("turns" in line, "one turn waits, counted once: $line")
                assertFalse(WAITING in line(head, model, session = "another-session"), "and on no other session's line")
                turn.cancelAndJoin()
            }
        }

    @Test
    fun `a head named apart from its provider shows what its gateway turns cost and how full the context is`() =
        running {
            val answer = gatewayTurn("claude-acme--acme-1")
            assertTrue("acme-ok" in answer, answer)
            // 1,000 input tokens at $1,000 per million.
            val line = lineOnce("claude-acme", "claude-acme--acme-1", reported = usageOf(answer)) { '$' in it }
            assertTrue("$1.00" in line, "the turn's cost: $line")
            assertTrue("1k/200k" in line, "the turn's context: $line")
        }

    @Test
    fun `a turn sent to the head's own port still shows on its line, beside the gateway's`() = running {
        val answer = turn("http://127.0.0.1:$aliasPort", management, "acme-1")
        assertTrue("acme-ok" in answer, answer)
        val line = lineOnce("claude-acme", "acme-1", reported = usageOf(answer)) { '$' in it }
        assertTrue("$1.00" in line && "1k/200k" in line, line)
    }

    private suspend fun gatewayTurn(model: String, stream: Boolean = false): String =
        turn("http://127.0.0.1:$controlPort/door", gateway, model, stream)

    private suspend fun turn(base: String, key: String, model: String, stream: Boolean = false): String =
        client.post("$base/v1/messages") {
            header("Authorization", "Bearer $key")
            header("Content-Type", "application/json")
            header("x-claude-code-session-id", SESSION)
            header(CLIENT_WALL_HEADER, "3600000")
            setBody(
                """{"model":"$model","max_tokens":64,"stream":$stream,""" +
                    """"messages":[{"role":"user","content":"hello"}]}""",
            )
        }.bodyAsText()

    /** The usage a reply reported, as the client posts it back. */
    private fun usageOf(answer: String): String =
        Json.parseToJsonElement(answer).jsonObject.getValue("usage").toString()

    /** The line once [ready], a turn's hold and its row both landing just after what a client sees; the last one read when
     *  it never is, for the assertion that follows to show. */
    private suspend fun lineOnce(
        head: String,
        model: String,
        reported: String? = null,
        ready: (String) -> Boolean,
    ): String {
        var line = ""
        withTimeoutOrNull(10.seconds) {
            while (true) {
                line = line(head, model, reported)
                if (ready(line)) break
                delay(100.milliseconds)
            }
        }
        return line
    }

    private suspend fun line(
        head: String,
        model: String,
        reported: String? = null,
        session: String = SESSION,
    ): String {
        val usage = reported?.let { ""","current_usage":$it""" }.orEmpty()
        return client.post("http://127.0.0.1:$controlPort/statusline/$head") {
            header("Authorization", "Bearer $management")
            header("Content-Type", "application/json")
            setBody(
                """{"session_id":"$session","model":{"id":"$model","display_name":"$model"},""" +
                    """"context_window":{"context_window_size":200000$usage}}""",
            )
        }.bodyAsText().replace(ANSI, "")
    }

    private fun running(checks: suspend () -> Unit) = runBlocking {
        val topology = TopologyLoader.parse(toml())
        assertTrue(topology.off.isEmpty(), "every part of the config is on: ${topology.off}")
        val daemon = Daemon(
            topology = topology,
            statePaths = statePaths,
            log = { logged.add(it) },
            refreshCall = { _, _ -> RefreshAttempt.Denied("test-denied") },
        )
        try {
            daemon.start()
            runCatching { awaitListening(controlPort, aliasPort) }
                .getOrElse { throw AssertionError("${it.message}; daemon log:\n${logged.joinToString("")}", it) }
            checks()
        } finally {
            daemon.stop()
        }
    }

    private fun toml(): String = listOf(
        "[daemon]\ncontrol_port = $controlPort\n",
        chatProviderToml(tmp, "acme", acme),
        RATES,
        chatProviderToml(tmp, "solo", solo),
        RATES,
        head("claude-acme", "acme", aliasPort),
        head("solo", "solo", TestPorts.reserve()),
    ).joinToString("\n")

    private fun head(key: String, provider: String, port: Int) = """
        [heads.$key]
        provider = "$provider"
        port = $port
        discovery_prefix = "legacy-$key--"
        pinned_model = "$provider-1"
        claude = { command = "run-$key" }
    """.trimIndent()
}

private const val SESSION = "a1b2c3d4-0000-4000-8000-000000000001"
private const val WAITING = "plan limit reached: waiting until"
private const val RATES = "rates = { input = 1000.0, cache_read = 100.0, output = 1.0 }"
private val ANSI = Regex("\u001b\\[[0-9;]*m")
