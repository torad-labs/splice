// Dec 17, 2026: xAI refused a single-key provider's turn with a team limit of 0/0 (its plan grants no requests), the
// person read the right sentence, and `splice accounts` still listed xai AVAILABLE, 1 of 1 login open. A pooled login
// kept such a block; the one login of a provider with no pool had nowhere to keep it. This runs the whole path in one
// real daemon: the refused turn through the door, the availability `splice accounts` reads, a restart, and the served
// turn that ends the block.
package splice.app.desktop

import io.ktor.client.HttpClient
import io.ktor.client.engine.cio.CIO
import io.ktor.client.request.get
import io.ktor.client.request.header
import io.ktor.client.request.post
import io.ktor.client.request.setBody
import io.ktor.client.statement.bodyAsText
import kotlinx.coroutines.runBlocking
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import splice.accounts.availability.AccountAvailabilityJson
import splice.accounts.availability.AvailabilityReport
import splice.accounts.availability.AvailabilityStatus
import splice.accounts.availability.AvailabilitySummaryText
import splice.app.Daemon
import splice.core.auth.RefreshAttempt
import splice.core.testing.TestPorts
import splice.head.awaitListening
import splice.storage.config.FileHeldKey
import splice.storage.config.MgmtKey
import splice.storage.config.StatePaths
import splice.topology.TopologyLoader
import java.nio.file.Files
import java.nio.file.Path

class SingleLoginPlanBlockDaemonTest {
    private val client = HttpClient(CIO)
    private val logged = java.util.concurrent.CopyOnWriteArrayList<String>()
    private val controlPort = TestPorts.reserve()
    private val xai = FormatProvider(Format.RESPONSES, "grok-4.7", "grok-ok")

    @TempDir
    lateinit var tmp: Path

    private val statePaths by lazy { StatePaths(baseOverride = tmp.resolve("state")) }
    private val terminal by lazy { FileHeldKey(statePaths.terminalKeyFile, "splice-terminal-", "claude", "", {}).get() }

    @Test
    fun `a single login its provider refused until the owner changes the plan reads blocked until a turn is served`() =
        runBlocking {
            try {
                val selector = running {
                    val open = report().providers.single { it.provider == "xai" }
                    assertEquals(AvailabilityStatus.AVAILABLE, open.status, "before any refusal: $open")
                    val selector = open.models.readyModels.single()

                    xai.refusing = 429 to ZERO_LIMIT_429
                    val (status, body) = post(selector)
                    assertTrue(status != 200, "the refused turn ends: $body")
                    assertBlocked(report())
                    selector
                }
                running {
                    // The provider's word on the login outlives a restart, as a pooled login's does.
                    assertBlocked(report())
                    xai.refusing = null
                    val (status, body) = post(selector)
                    assertEquals(200, status, body)
                    assertTrue("grok-ok" in body, body)
                    val served = report()
                    val row = served.providers.single { it.provider == "xai" }
                    assertEquals(AvailabilityStatus.AVAILABLE, row.status, "$served")
                    assertTrue(served.filterAvailable().providers.any { it.provider == "xai" }, "$served")
                }
            } finally {
                xai.stop()
                client.close()
            }
        }

    @Test
    fun `a single key its provider refused reads unauthenticated until a new key is set`() = runBlocking {
        try {
            running {
                val selector = report().providers.single { it.provider == "xai" }.models.readyModels.single()
                xai.refusing = 401 to """{"code":"unauthenticated","error":"Incorrect API key provided"}"""
                val (status, body) = post(selector)
                assertTrue(status != 200, "the refused turn ends: $body")

                val refused = report()
                val row = refused.providers.single { it.provider == "xai" }
                assertEquals(AvailabilityStatus.UNAUTHENTICATED, row.status, "$row")
                assertEquals(REFUSED, row.reason)
                val available = AvailabilitySummaryText().tableLines(refused, availableOnly = true)
                assertTrue(available.none { it.startsWith("xai") }, "`splice accounts --available`: $available")

                // A new key is a new credential: nothing the provider said of the old one holds it.
                Files.writeString(tmp.resolve("xai.json"), """{"api_key":"fixture-xai-new"}""")
                val renewed = report().providers.single { it.provider == "xai" }
                assertEquals(AvailabilityStatus.AVAILABLE, renewed.status, "$renewed")
            }
        } finally {
            xai.stop()
            client.close()
        }
    }

    @Test
    fun `a DeepSeek balance refusal ends the turn and stays exhausted until a funded turn succeeds`() = runBlocking {
        val deepSeek = FormatProvider(Format.MESSAGES, "deepseek-flash", "funded")
        try {
            val config = toml() + "\n" + """

                [providers.deepseek]
                dialect = "anthropic-passthrough"
                base_url = "${deepSeek.baseUrl}"
                auth = { kind = "api-key", file = "${tmp.resolve("xai.json").toString().replace("\\", "/")}" }
                [[providers.deepseek.models]]
                id = "deepseek-flash"
                context_window = 128000
            """.trimIndent()
            val selector = running(config) {
                val id = report().providers.single { it.provider == "deepseek" }.models.readyModels.single()
                // DeepSeek's answer on Dec 20, 2026, 9:41 PM CT, verbatim but for the request id.
                deepSeek.refusing = 402 to """
                    {"type":"error","error":{"type":"billing_error","message":"Insufficient Balance (request_id: x)"}}
                """.trimIndent()
                val (status, body) = post(id)
                assertEquals(400, status, body)
                assertTrue("Add credit" in body && "rate_limit_error" !in body, body)
                assertEquals(1, deepSeek.turns.size)
                val refused = report()
                val row = refused.providers.single { it.provider == "deepseek" }
                assertEquals(AvailabilityStatus.EXHAUSTED, row.status, "$row")
                assertTrue("Insufficient balance" in row.reason, row.reason)
                assertTrue(refused.filterAvailable().providers.none { it.provider == "deepseek" })
                assertTrue(refused.filterAvailable().providers.any { it.provider == "xai" })
                val listed = AvailabilitySummaryText().tableLines(refused, availableOnly = true)
                assertTrue(listed.none { it.startsWith("deepseek") }, "`splice accounts --available`: $listed")
                id
            }
            running(config) {
                assertTrue(report().filterAvailable().providers.none { it.provider == "deepseek" })
                deepSeek.refusing = null
                assertEquals(200, post(selector).first)
                assertTrue(report().filterAvailable().providers.any { it.provider == "deepseek" })
            }
        } finally {
            deepSeek.stop()
            xai.stop()
            client.close()
        }
    }

    private fun assertBlocked(report: AvailabilityReport) {
        val row = report.providers.single { it.provider == "xai" }
        assertEquals(AvailabilityStatus.UNAUTHENTICATED, row.status, "$row")
        assertEquals(BLOCKED, row.reason)
        assertTrue(report.filterAvailable().providers.none { it.provider == "xai" }, "$report")
        val text = AvailabilitySummaryText()
        val all = text.tableLines(report)
        assertTrue(all.any { it.startsWith("xai") && it.endsWith(BLOCKED) }, "`splice accounts`: $all")
        val available = text.tableLines(report, availableOnly = true)
        assertTrue(available.none { it.startsWith("xai") }, "`splice accounts --available`: $available")
    }

    private suspend fun report(): AvailabilityReport {
        val response = client.get("http://127.0.0.1:$controlPort/api/accounts/availability") {
            header("Authorization", "Bearer ${MgmtKey(statePaths).get()}")
        }
        val body = response.bodyAsText()
        assertEquals(200, response.status.value, body)
        return requireNotNull(AccountAvailabilityJson.decode(body)) { body }
    }

    private suspend fun post(selector: String): Pair<Int, String> {
        val response = client.post("http://127.0.0.1:$controlPort/door/v1/messages") {
            header("Authorization", "Bearer $terminal")
            header("Content-Type", "application/json")
            header("x-claude-code-session-id", "single-login-plan-block")
            setBody(
                """{"model":"$selector","max_tokens":64,"stream":false,""" +
                    """"messages":[{"role":"user","content":"hello"}]}""",
            )
        }
        return response.status.value to response.bodyAsText()
    }

    private suspend fun <T> running(config: String = toml(), checks: suspend () -> T): T {
        val daemon = Daemon(
            topology = TopologyLoader.parse(config),
            statePaths = statePaths,
            log = { logged.add(it) },
            refreshCall = { _, _ -> RefreshAttempt.Denied("test-denied") },
        )
        try {
            daemon.start()
            runCatching { awaitListening(controlPort) }
                .getOrElse { throw AssertionError("${it.message}; daemon log:\n${logged.joinToString("")}", it) }
            return checks()
        } finally {
            daemon.stop()
        }
    }

    private fun toml(): String {
        val file = tmp.resolve("xai.json")
        if (!Files.exists(file)) Files.writeString(file, """{"api_key":"fixture-xai"}""")
        return """
            [daemon]
            control_port = $controlPort

            [providers.xai]
            dialect = "openai-responses"
            base_url = "${xai.baseUrl}"
            auth = { kind = "api-key", file = "${file.toString().replace("\\", "/")}" }
            [[providers.xai.models]]
            id = "grok-4.7"
            context_window = 500000
        """.trimIndent()
    }
}

private const val BLOCKED =
    "0 of 1 login open · Blocked: its plan has no access; its owner changes the plan in console.x.ai"

/** The 429 of Dec 17, 2026: a team xAI grants no requests at all, which no wait or re-send changes. */
private const val ZERO_LIMIT_429 =
    """{"code":"resource-exhausted","error":"Too many requests for team T and model grok-4.7. """ +
        """Your team's rate limit is — Requests per Minute (actual/limit): 0/0. """ +
        """Your rate limit tier is determined based on your cumulative spend."}"""

private const val REFUSED = "0 of 1 login open · its provider refused the credential; sign in again or set a new key"
