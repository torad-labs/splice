// splice.toml's `[desktop]` windows reach the counts a Claude Desktop Code-tab turn reports (issue #791), on a row the
// picker spells with the 1M hint: Desktop's Claude Code sends the model without the hint and with the 1M beta, the door
// routes it to the provider's `[1m]` row, and the counts it reports are scaled to the configured big window, the one
// this install's Desktop divides by, rather than to the client's own million.
package splice.app.desktop

import io.ktor.client.request.get
import io.ktor.client.request.header
import io.ktor.client.request.post
import io.ktor.client.request.setBody
import io.ktor.client.statement.bodyAsText
import io.ktor.http.ContentType
import io.ktor.http.contentType
import io.ktor.server.application.ApplicationCall
import io.ktor.server.routing.get
import io.ktor.server.routing.post
import io.ktor.server.routing.routing
import io.ktor.server.testing.testApplication
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import splice.app.provider.ServedProvider
import splice.app.provider.ServingProviders
import splice.core.config.UserHome
import splice.core.model.ModelCatalog
import splice.core.model.ModelEntry
import splice.core.topology.Topology
import splice.core.topology.desktop.DesktopConfig
import splice.core.usage.QuotaFull
import splice.core.util.LogSink
import splice.desktop.DesktopCaller
import splice.desktop.DesktopDoor
import splice.desktop.NetworkCaller
import splice.desktop.ProviderLogin
import splice.desktop.catalog.CatalogFile
import splice.desktop.catalog.DesktopProviders
import splice.desktop.catalog.PublishedCatalog
import splice.desktop.catalog.SelectorAliases
import splice.desktop.lane.TerminalDoor
import splice.desktop.record.DesktopKey
import splice.desktop.record.DesktopRecords
import splice.head.GatewayTurn
import splice.head.ProviderRuntime
import splice.head.scripted.HeadShape
import splice.head.scripted.HeadlessProvider
import splice.head.scripted.HeadlessWindows
import splice.head.scripted.reply
import splice.head.scripted.withScriptedHeads
import splice.storage.config.ConfigService
import splice.storage.config.StatePaths
import splice.usage.UsageHead
import splice.usage.UsageHeadLookup
import splice.usage.UsageHeadStatusline
import splice.usage.UsageHeadWarn
import splice.usage.quota.HeadUsageSource
import splice.usage.quota.UsageView
import splice.usage.statusline.StatuslineRoute
import java.nio.file.Files
import java.nio.file.Path

class DesktopDoorWindowTest {
    /** The scripted provider's one row, spelled with the 1M hint; it declares a 200,000 window. */
    private val row = "muse-spark[1m]"
    private val prefix = "claude-scripted-headless-chat--"

    @Test
    fun `a 1M row's Code-tab counts scale to the configured big window, not the client's million`(
        @TempDir tmp: Path,
    ) = runTest {
        withScriptedHeads(tmp) {
            provider.script(reply { chatAnswer("answered") })
            val runtime = headless.chat(HeadShape(model = row)).runtime
            // The provider reports 12 input tokens on a row that declares 200,000. Desktop's shipped million scales
            // them by 1,000,000/200,000, which is today's count with no `[desktop]` table.
            assertEquals(60L, reportedInput(asked(tmp.resolve("shipped"), runtime, DesktopConfig(), TURN)))
            val servedSuffix = Ask(row, emptyList(), model = "$prefix$row")
            val literal = asked(tmp.resolve("literal"), runtime, DesktopConfig(), TURN, servedSuffix)
            assertEquals(60L, reportedInput(literal))
            // With `code_window_1m = 640000`, the window this install's Desktop gives a 1M pick, they scale by
            // 640,000/200,000: the client compacts at the row's own window under the window it really holds.
            val configured = DesktopConfig(codeWindow1m = 640_000)
            assertEquals(38L, reportedInput(asked(tmp.resolve("configured"), runtime, configured, TURN)))
            // A count of the same request is scaled the same way: the shipped answer is five times the raw
            // estimate, the configured one 3.2 times it.
            val shipped = countOf(asked(tmp.resolve("shipped-count"), runtime, DesktopConfig(), COUNT))
            val counted = countOf(asked(tmp.resolve("configured-count"), runtime, configured, COUNT))
            assertTrue(shipped > 0, "a prompt that has text counts to something: $shipped")
            assertEquals((shipped / 5 * 3.2).toLong(), counted)
        }
    }

    @Test
    fun `a legacy Desktop record cannot make a turn or count underreport its input`(@TempDir tmp: Path) = runTest {
        withScriptedHeads(tmp) {
            provider.script(reply { chatAnswer("answered") })
            val model = "claude-opus-5-5"
            val runtime = headless.chat(HeadShape(model = model), windows = HeadlessWindows(1_000_000)).runtime
            val request = Ask(model, headers = emptyList(), window = 1_000_000)
            val state = tmp.resolve("upgrade")
            val file = StatePaths(baseOverride = state.resolve("state")).desktopFile
            Files.createDirectories(file.parent)
            Files.writeString(file, """{"on":true,"window":80000}""")
            assertEquals(12L, reportedInput(asked(state, runtime, DesktopConfig(), TURN, request)))
            val stream = asked(state, runtime, DesktopConfig(), TURN, request.copy(stream = true))
            assertEquals(12L, reportedInput(streamUsage(stream)))
            val raw = countOf(asked(tmp.resolve("fresh"), runtime, DesktopConfig(), COUNT, request))
            assertEquals(raw, countOf(asked(state, runtime, DesktopConfig(), COUNT, request)))
        }
    }

    @Test
    fun `a gateway selector uses the launch header for turns streams and token estimates`(
        @TempDir tmp: Path,
    ) = runTest {
        withScriptedHeads(tmp) {
            provider.script(reply { chatAnswer("answered") })
            val runtime = headless.chat(HeadShape(model = "muse-spark")).runtime
            val bare = Ask("muse-spark", headers = emptyList(), model = "${prefix}muse-spark")
            val raw = countOf(asked(tmp, runtime, DesktopConfig(), COUNT, bare))
            val beta = bare.copy(headers = listOf("anthropic-beta" to "context-1m-2025-08-07"))
            assertEquals(raw * 5, countOf(asked(tmp, runtime, DesktopConfig(), COUNT, beta)))
            val launch = bare.copy(headers = listOf("x-splice-client-window" to "400000"))
            assertEquals(24L, reportedInput(asked(tmp, runtime, DesktopConfig(), TURN, launch)))
            val stream = asked(tmp, runtime, DesktopConfig(), TURN, launch.copy(stream = true))
            assertEquals(24L, reportedInput(streamUsage(stream)))
            assertEquals(raw * 2, countOf(asked(tmp, runtime, DesktopConfig(), COUNT, launch)))
        }
    }

    @Test
    fun `a beta-free app request on a preferred 1M row reports real counts`(@TempDir tmp: Path) = runTest {
        withScriptedHeads(tmp) {
            provider.script(reply { chatAnswer("answered") })
            val row = "claude-fable-5-2[1m]"
            val runtime = headless.chat(HeadShape(model = row), windows = HeadlessWindows(1_000_000)).runtime
            val bare = Ask(row, emptyList(), model = "claude-fable-5-2", window = 1_000_000)
            val app = bare.copy(headers = listOf("x-splice-desktop" to "app"))
            val discovery = Json.parseToJsonElement(asked(tmp, runtime, DesktopConfig(), MODELS, app)).jsonObject
            val published = discovery.getValue("data").jsonArray.single().jsonObject
            assertEquals("true", published.getValue("prefer_1m").jsonPrimitive.content)
            assertEquals(12L, reportedInput(asked(tmp, runtime, DesktopConfig(), TURN, app)))
            val raw = countOf(asked(tmp, runtime, DesktopConfig(), COUNT, bare))
            assertEquals(raw, countOf(asked(tmp, runtime, DesktopConfig(), COUNT, app)))
        }
    }

    @Test
    fun `an unconfigured app request reports exact real counts and honors explicit desktop config`(
        @TempDir tmp: Path,
    ) = runTest {
        withScriptedHeads(tmp) {
            provider.script(reply { chatAnswer("answered") })
            val model = "local-accel-model"
            val runtime = headless.chat(HeadShape(model = model), windows = HeadlessWindows(294_912)).runtime
            val app = Ask(model, listOf("x-splice-desktop" to "app"), model = "$prefix$model", window = 294_912)
            // With no `[desktop]` table in splice.toml, counts stay 1:1 (never scaled down by a hardcoded 200k).
            assertEquals(12L, reportedInput(asked(tmp.resolve("raw"), runtime, DesktopConfig(), TURN, app)))
            val stream = asked(tmp.resolve("stream"), runtime, DesktopConfig(), TURN, app.copy(stream = true))
            assertEquals(12L, reportedInput(streamUsage(stream)))
            // When `[desktop] code_window = 500000` is explicitly configured in splice.toml, counts scale up so
            // Desktop auto-compacts before hitting 294,912.
            val configured = DesktopConfig(codeWindow = 500_000)
            assertEquals(20L, reportedInput(asked(tmp.resolve("cfg"), runtime, configured, TURN, app)))
        }
    }

    @Test
    fun `a beta-free gateway model can use its advertised large runtime window`(@TempDir tmp: Path) = runTest {
        withScriptedHeads(tmp) {
            provider.script(reply { chatAnswer("answered") })
            val model = "muse-spark"
            val runtime = headless.chat(HeadShape(model = model), windows = HeadlessWindows(1_000_000)).runtime
            val app = Ask(model, listOf("x-splice-desktop" to "app"), model = "$prefix$model", window = 2_000_000)
            val discovery = Json.parseToJsonElement(asked(tmp, runtime, DesktopConfig(), MODELS, app)).jsonObject
            val advertised = discovery.getValue("data").jsonArray.single().jsonObject.getValue("runtime").jsonObject
            assertEquals("2000000", advertised.getValue("max_input_tokens").jsonPrimitive.content)
            assertEquals(24L, reportedInput(asked(tmp, runtime, DesktopConfig(), TURN, app)))
        }
    }

    @Test
    fun `a Code-tab request on a model narrower than clientLaunchWindow reports exact counts unless below 100k`(
        @TempDir tmp: Path,
    ) = runTest {
        withScriptedHeads(tmp) {
            provider.script(
                reply { chatAnswer("answered") },
                reply { chatAnswer("answered") },
            )
            // ScriptedHeads leaves pinnedModel blank and defaultContextWindow at 200,000, so clientLaunchWindow is
            // 200,000 while this row's own contextWindow is 140,000 (the same shape as Codex pinned 400k vs Astra 272k).
            val astraId = "gpt-6.3-astra"
            val runtime = headless.chat(
                HeadShape(model = astraId),
                windows = HeadlessWindows(140_000),
            ).runtime
            val codeAsk = Ask(astraId, headers = emptyList(), model = "$prefix$astraId", window = 140_000)
            val catalog = ModelCatalog(
                discoveryPrefix = prefix,
                models = listOf(
                    ModelEntry("gpt-6.1-sol", label = "Sol", contextWindow = 200_000),
                    ModelEntry(astraId, label = "Astra", contextWindow = 140_000, maxContextWindow = 872_000),
                ),
                defaultContextWindow = 200_000,
                pinnedModel = "gpt-6.1-sol",
            )
            assertEquals(
                12L,
                reportedInput(asked(tmp.resolve("astra"), runtime, DesktopConfig(), TURN, codeAsk, catalog)),
                "Code-tab turns carry per-model autoCompactWindow and must not inflate against clientLaunchWindow",
            )
            val tinyId = "inkling-mini"
            val smallRuntime = headless.chat(
                HeadShape(model = tinyId),
                windows = HeadlessWindows(10_240),
            ).runtime
            val tinyAsk = Ask(tinyId, headers = emptyList(), model = "$prefix$tinyId", window = 10_240)
            val tinyReported =
                reportedInput(asked(tmp.resolve("tiny"), smallRuntime, DesktopConfig(), TURN, tinyAsk))
            assertTrue(tinyReported > 1_000L, "sub-100k models omitted from desktop-code-windows must still scale up")
        }
    }

    // A person whose request is too long for its model reads how far over it is and which of the door's other models
    // hold it, by the ids the door lists, so they can pick one and send again. A smaller model is not named.
    @Test
    fun `a request too long for its model names the door's models that hold it`(@TempDir tmp: Path) = runTest {
        withScriptedHeads(tmp) {
            provider.script(reply { status(400); body(CONTEXT_EXCEEDED) })
            val astraId = "gpt-6.3-astra"
            val runtime = headless.chat(HeadShape(model = astraId), windows = HeadlessWindows(140_000)).runtime
            val catalog = ModelCatalog(
                discoveryPrefix = prefix,
                models = listOf(
                    ModelEntry("gpt-6.1-sol", label = "Sol", contextWindow = 400_000),
                    ModelEntry("inkling-mini", label = "Inkling", contextWindow = 100_000),
                    ModelEntry(astraId, label = "Astra", contextWindow = 140_000),
                ),
                defaultContextWindow = 200_000,
                pinnedModel = "gpt-6.1-sol",
            )
            val ask = Ask(astraId, headers = emptyList(), model = "$prefix$astraId", window = 140_000, answers = 400)

            val refusal = asked(tmp.resolve("long"), runtime, DesktopConfig(), TURN, ask, catalog)

            val line = "[splice] This first message is too long for scripted-headless-chat. It is 150,000 tokens " +
                "and scripted-headless-chat's model holds 140,000, so switch to " +
                "`claude-scripted-headless-chat--oai-6.1-sol`."
            assertTrue(line in refusal, refusal)
            assertTrue("inkling" !in refusal && "astra" !in refusal, refusal)
        }
    }

    // door-network, decision 6: the relay to another machine's door holds Desktop's key back, so its Desktop is answered
    // there as that machine, whose terminal sessions hold the starting model's window.
    @Test
    fun `another machine's Desktop is counted against the model it runs, not the one its terminal starts on`(
        @TempDir tmp: Path,
    ) = runTest {
        withScriptedHeads(tmp) {
            provider.script(reply { chatAnswer("answered") }, reply { chatAnswer("answered") })
            val model = "gpt-6.3-astra"
            val runtime = headless.chat(HeadShape(model = model), windows = HeadlessWindows(140_000)).runtime
            val terminal = Ask(model, headers = emptyList(), model = "$prefix$model", window = 140_000)
            val app = terminal.copy(headers = listOf("x-splice-desktop" to "app"))
            val catalog = ModelCatalog(
                discoveryPrefix = prefix,
                models = listOf(
                    ModelEntry("gpt-6.1-sol", label = "Sol", contextWindow = 200_000),
                    ModelEntry(model, label = "Astra", contextWindow = 140_000),
                ),
                defaultContextWindow = 200_000,
                pinnedModel = "gpt-6.1-sol",
            )
            val desktop = asked(tmp.resolve("app"), runtime, DesktopConfig(), NETWORK_TURN, app, catalog)
            assertEquals(12L, reportedInput(desktop))
            val claude = asked(tmp.resolve("terminal"), runtime, DesktopConfig(), NETWORK_TURN, terminal, catalog)
            assertTrue(reportedInput(claude) > 12L, "a terminal session there holds the starting model's 200,000")
        }
    }

    @Test
    fun `statusline displays the real usage from the reply not the window posted with it`(
        @TempDir tmp: Path,
    ) = runTest {
        withScriptedHeads(tmp) {
            provider.script(reply { chatAnswer("answered") })
            val model = "muse-spark"
            val provider = headless.chat(HeadShape(model = model))
            val session = "code-session"
            val headers = listOf("x-claude-code-session-id" to session)
            val ask = Ask(model, headers, model = "$prefix$model")
            val raw = asked(tmp, provider.runtime, DesktopConfig(), TURN, ask)
            val launch = ask.copy(headers = headers + ("x-splice-client-window" to "100000"))
            val scaled = asked(tmp, provider.runtime, DesktopConfig(), TURN, launch)
            assertEquals(12L, reportedInput(raw))
            assertEquals(6L, reportedInput(scaled))
            val streamed = streamUsage(asked(tmp, provider.runtime, DesktopConfig(), TURN, launch.copy(stream = true)))
            assertEquals(6L, reportedInput(streamed))
            listOf(raw, scaled, streamed).forEach { reply ->
                val line = posted(tmp, provider, ask, session, reply)
                assertTrue("12/200k" in line, line)
            }
        }
    }

    private fun posted(tmp: Path, provider: HeadlessProvider, ask: Ask, session: String, reply: String): String {
        val served = Served(provider.runtime, ask)
        val head = UsageHead(
            key = served.key,
            label = served.key,
            usage = served.usage,
            warn = UsageHeadWarn(80, 0),
            statusline = UsageHeadStatusline(served.catalog, provider.clientWindows),
        )
        val route = StatuslineRoute(UsageHeadLookup { listOf(head) }, ConfigService(StatePaths(baseOverride = tmp)))
        val usage = Json.parseToJsonElement(reply).jsonObject.getValue("usage")
        var line = ""
        testApplication {
            routing { post("/statusline/{head}") { route.statusline(call) } }
            line = client.post("/statusline/${served.key}") {
                setBody(
                    """{"session_id":"$session","model":{"id":"${ask.model}"},"context_window":""" +
                        """{"context_window_size":100000,"current_usage":$usage}}""",
                )
            }.bodyAsText()
        }
        return line
    }

    private data class Ask(
        val row: String,
        val headers: List<Pair<String, String>>,
        val model: String = row,
        val stream: Boolean = false,
        val window: Long = 200_000,
        /** The status the door answers this ask with. */
        val answers: Int = 200,
    ) {
        val body: String
            get() = """{"model":"$model","max_tokens":64,"stream":$stream,""" +
                """"messages":[{"role":"user","content":"hello"}]}"""
    }

    private fun asked(
        state: Path,
        runtime: ProviderRuntime,
        desktop: DesktopConfig,
        path: String,
        ask: Ask = Ask(
            row,
            listOf("x-splice-desktop" to "app", "anthropic-beta" to "context-1m-2025-08-07"),
            model = "${prefix}muse-spark",
        ),
        catalogOverride: ModelCatalog? = null,
    ): String =
        UserHome.within(state.resolve("home")) {
            val log = LogSink {}
            val paths = StatePaths(baseOverride = state.resolve("state"))
            val key = DesktopKey(paths.desktopKeyFile, log)
            val records = DesktopRecords(paths.desktopFile, log).also { r -> r.update { it.copy(on = true) } }
            val providers = DesktopProviders(
                serving = ServingProviders { listOf(Served(runtime, ask, catalogOverride)) },
                desktopOnly = ServingProviders { emptyList() },
                aliases = SelectorAliases(emptyList()),
                published = PublishedCatalog(CatalogFile(paths.modelCatalogFile, log), Dispatchers.IO),
            )
            val door = DesktopDoor(listOf(DesktopCaller(key, records, log)), providers, desktop = desktop)
            val lane = TerminalDoor(Topology(), paths, log).open(providers, "http://127.0.0.1/door").first
            val network = NetworkCaller(lane, "devbox")
            var text = ""
            testApplication {
                providers.publish()
                routing {
                    get(MODELS) { door.models(call) }
                    post(TURN) { door.messages(call) }
                    post(COUNT) { door.countTokens(call) }
                    post(NETWORK_TURN) { door.answerAs(call, network, counting = false) }
                }
                val bearer = if (path == NETWORK_TURN) "Bearer splice-lan" else "Bearer ${key.get()}"
                val response = if (path == MODELS) {
                    client.get(path) { header("Authorization", bearer) }
                } else {
                    client.post(path) {
                        contentType(ContentType.Application.Json)
                        header("Authorization", bearer)
                        header("anthropic-beta", "claude-code-20250219")
                        ask.headers.forEach { (name, value) -> header(name, value) }
                        setBody(ask.body)
                    }
                }
                text = response.bodyAsText()
                assertEquals(ask.answers, response.status.value, text)
            }
            text
        }

    private fun streamUsage(stream: String): String =
        stream.lineSequence().filter { it.startsWith("data: ") }
            .map { it.removePrefix("data: ") }
            .first { Json.parseToJsonElement(it).jsonObject["type"]?.jsonPrimitive?.content == "message_delta" }

    private fun reportedInput(answer: String): Long =
        Json.parseToJsonElement(answer).jsonObject.getValue("usage").jsonObject
            .getValue("input_tokens").jsonPrimitive.content.toLong()

    private fun countOf(answer: String): Long =
        Json.parseToJsonElement(answer).jsonObject.getValue("input_tokens").jsonPrimitive.content.toLong()

    /** The scripted provider as the door reads it: its `[1m]` row under its selector, its turns run by [runtime]. */
    private inner class Served(
        private val runtime: ProviderRuntime,
        ask: Ask,
        catalogOverride: ModelCatalog? = null,
    ) : ServedProvider {
        override val key: String = "scripted-headless-chat"
        override val catalog: ModelCatalog = catalogOverride ?: ModelCatalog(
            discoveryPrefix = prefix,
            models = listOf(ModelEntry(ask.row, label = "Scripted", contextWindow = ask.window)),
            defaultContextWindow = ask.window,
        )
        override val tiers: Map<String, String> = emptyMap()
        override val pinnedModel: String = catalogOverride?.pinnedModel?.ifEmpty { ask.row } ?: ask.row
        override val dialect: String = "openai-chat"
        override val usage: HeadUsageSource = HeadUsageSource { UsageView(0L, 0, null) }
        override val usesLogin: Boolean = false
        override val forwardsClientAuth: Boolean = false
        override val maxRequestBytes: Int = 1_000_000
        override val requestReadTimeoutMs: Long = 10_000L
        override fun quotaFull(): QuotaFull? = null
        override suspend fun login(): ProviderLogin = ProviderLogin.Ready
        override suspend fun serve(call: ApplicationCall, turn: GatewayTurn) = runtime.serve(call, turn)
        override suspend fun countTokens(call: ApplicationCall, turn: GatewayTurn) = runtime.countTokens(call, turn)
    }
}

/** OpenAI's refusal of a request past its model's window, which states the window and what the request asked of it. */
private const val CONTEXT_EXCEEDED =
    """{"error":{"message":"This model's maximum context length is 140000 tokens. However, you requested 182000 """ +
        """tokens (150000 in the messages, 32000 in the completion).","type":"invalid_request_error",""" +
        """"param":"messages","code":"context_length_exceeded"}}"""
private const val TURN = "/door/v1/messages"
private const val COUNT = "/door/v1/messages/count_tokens"
private const val MODELS = "/door/v1/models"
private const val NETWORK_TURN = "/network/v1/messages"
