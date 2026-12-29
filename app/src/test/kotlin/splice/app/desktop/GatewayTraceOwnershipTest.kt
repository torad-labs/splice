package splice.app.desktop

import io.ktor.client.HttpClient
import io.ktor.client.engine.cio.CIO
import io.ktor.client.request.delete
import io.ktor.client.request.get
import io.ktor.client.request.header
import io.ktor.client.request.patch
import io.ktor.client.request.post
import io.ktor.client.request.put
import io.ktor.client.request.setBody
import io.ktor.client.statement.bodyAsText
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.ValueSource
import splice.app.Daemon
import splice.app.DaemonStartup
import splice.app.TopologyTraceHeads
import splice.app.head.HeadTraceStores
import splice.core.auth.RefreshAttempt
import splice.core.terminal.TerminalOutput
import splice.core.testing.TestPorts
import splice.core.util.EnvReader
import splice.head.awaitListening
import splice.head.awaitPerfRow
import splice.head.perfRows
import splice.head.trace.TraceCommand
import splice.storage.DayBodyBudget
import splice.storage.DayVolumeSpace
import splice.storage.config.FileHeldKey
import splice.storage.config.MgmtKey
import splice.storage.config.StatePaths
import splice.topology.TopologyLoader
import java.nio.file.Files
import java.nio.file.Path
import java.time.LocalDate
import java.time.ZoneOffset

/** Exercise real trace writes and caps without depending on free space on the test runner. */
internal fun gatewayTraceStores(paths: StatePaths): HeadTraceStores =
    HeadTraceStores(paths, DayBodyBudget(space = DayVolumeSpace { Long.MAX_VALUE }))

internal abstract class GatewayTraceSupport {
    @TempDir
    lateinit var tmp: Path

    protected val paths: StatePaths by lazy { StatePaths(baseOverride = tmp.resolve("state")) }
    protected val config: Path by lazy { tmp.resolve("splice.toml") }
    protected val control: Int = TestPorts.reserve()
    protected val head: Int = TestPorts.reserve()
    protected val api: String = "http://127.0.0.1:$control/api/heads"
    protected val management: String by lazy { MgmtKey(paths).get() }
    protected val client: HttpClient = HttpClient(CIO)

    protected suspend fun withProvider(check: suspend (FormatProvider) -> Unit) {
        val upstream = FormatProvider(Format.CHAT, "chat", "hello")
        try {
            check(upstream)
        } finally {
            upstream.stop()
            client.close()
        }
    }

    protected suspend fun running(check: suspend () -> Unit) {
        val daemon = configured()
        daemon.start()
        try {
            awaitListening(control)
            check()
        } finally {
            daemon.stop()
        }
    }

    protected suspend fun checkSwitches(directId: String, legacyId: String) {
        disable("box")
        assertEquals("true", get("providers.box/capture").text("enabled"))
        turn(gateway = true)
        turn(gateway = false)
        assertEquals(legacyId, read("box").text("turn"))
        val next = read("providers.box").text("turn")
        assertTrue(next != directId)
        disable("providers.box")
        turn(gateway = true)
        assertEquals(next, read("providers.box").text("turn"))
        val saved = TopologyLoader.parse(Files.readString(config))
        assertEquals("false", saved.providers.getValue("box").overrides["trace"])
        assertEquals("false", saved.heads.getValue("box").overrides["trace"])
    }

    protected fun daemon(upstream: FormatProvider): Daemon {
        Files.writeString(config, topology(upstream))
        return configured()
    }

    protected fun topology(upstream: FormatProvider): String {
        val file = Files.writeString(tmp.resolve("key.json"), """{"api_key":"fixture-only"}""")
        return """
            [daemon]
            control_port = $control
            state_dir = "${paths.stateDir}"
            [providers.box]
            dialect = "openai-chat"
            base_url = "${upstream.baseUrl}"
            auth = { kind = "api-key", file = "$file" }
            models = [{ id = "chat", context_window = 131072 }]
            [providers.box.overrides]
            traceRetentionDays = "6"
            traceMaxBodyChars = "32"
            [heads.box]
            provider = "box"
            port = $head
            discovery_prefix = "claude-box--"
            pinned_model = "chat"
            [heads.box.overrides]
            traceRetentionDays = "2"
            traceMaxBodyChars = "4096"
        """.trimIndent()
    }

    protected fun configured(): Daemon {
        return Daemon(
            TopologyLoader.parse(Files.readString(config)),
            paths,
            topologyPath = config,
            refreshCall = { _, _ -> RefreshAttempt.Denied("test-denied") },
            startup = DaemonStartup(traceStores = gatewayTraceStores(paths)),
        )
    }

    protected suspend fun turn(gateway: Boolean) {
        val key = if (gateway) {
            FileHeldKey(paths.terminalKeyFile, "splice-terminal-", "claude", "", {}).get()
        } else {
            management
        }
        val url = if (gateway) "$control/door" else "$head"
        val text = if (gateway) "gateway-message" else "listener-message"
        val ledger = paths.perfStatsFile("box")
        val before = perfRows(ledger).size
        val response = client.post("http://127.0.0.1:$url/v1/messages") {
            header("Authorization", "Bearer $key")
            header("Content-Type", "application/json")
            setBody(
                """{"model":"claude-box--chat","messages":[{"role":"user","content":"$text"}],""" +
                    """"max_tokens":64,"stream":false}""",
            )
        }
        assertEquals(200, response.status.value, response.bodyAsText())
        // The client can finish before the server queues the trace. The turn's perf row follows it
        // on the same file lane, even with capture off, so both positive and negative reads are safe.
        checkNotNull(awaitPerfRow(ledger, from = before) { true }) { "No completed turn for $text" }
    }

    protected fun read(key: String): JsonObject =
        trace(key, "--last", "1", "--json").map { Json.parseToJsonElement(it).jsonObject }.first { "client" in it }

    protected fun trace(key: String, vararg args: String): List<String> {
        val lines = mutableListOf<String>()
        val command = TraceCommand(
            TerminalOutput { lines += it },
            TerminalOutput { error(it) },
            TopologyTraceHeads(),
            { paths.traceDir },
        )
        val env = EnvReader { if (it == "SPLICE_CONFIG") "$config" else null }
        assertTrue(command.trace(listOf(key, *args), env))
        return lines
    }

    protected suspend fun get(path: String): JsonObject {
        val response = client.get("$api/$path") { header("Authorization", "Bearer $management") }
        val body = response.bodyAsText()
        assertEquals(200, response.status.value, body)
        return Json.parseToJsonElement(body).jsonObject
    }

    protected suspend fun disable(key: String) {
        val response = client.put("$api/$key/capture") {
            header("Authorization", "Bearer $management")
            header("Content-Type", "application/json")
            setBody("""{"enabled":false}""")
        }
        assertEquals(200, response.status.value, response.bodyAsText())
        assertEquals("false", get("$key/capture").text("enabled"))
    }

    protected fun JsonObject.text(field: String): String = getValue(field).jsonPrimitive.content
}

internal class GatewayTraceOwnershipTest : GatewayTraceSupport() {

    // GOOD TEST: it caught a real mistake (Nov 28 to Dec 28, 2026).
    @Test
    fun `a gateway and same-key listener keep their own days and body caps and can still read each turn`() =
        runBlocking {
            val upstream = FormatProvider(Format.CHAT, "chat", "hello")
            try {
                val oldDay = LocalDate.now(ZoneOffset.UTC).minusDays(3)
                Files.createDirectories(paths.traceDir)
                val older = Files.createFile(paths.traceDir.resolve("providers.box-$oldDay.jsonl"))
                val expired = Files.createFile(paths.traceDir.resolve("box-$oldDay.jsonl"))
                val daemon = daemon(upstream)
                daemon.start()
                try {
                    awaitListening(control)
                    awaitListening(head)
                    turn(gateway = true)
                    turn(gateway = false)
                    assertTrue(Files.exists(older), "a listener's shorter retention cannot delete a gateway day")
                    assertFalse(Files.exists(expired), "gateway retention must not extend a listener's days")
                    val direct = read("providers.box")
                    val legacy = read("box")
                    assertEquals(32, direct.getValue("client").jsonObject.text("body").length)
                    assertTrue("listener-message" in legacy.getValue("client").jsonObject.text("body"))
                    assertEquals("6", get("providers.box/trace/kept").text("kept_days"))
                    assertEquals("2", get("box/trace/kept").text("kept_days"))
                    get("box/trace?turn=${direct.text("turn")}")
                    get("box/trace?turn=${legacy.text("turn")}")
                    checkSwitches(direct.text("turn"), legacy.text("turn"))
                } finally {
                    daemon.stop()
                }
            } finally {
                client.close()
                upstream.stop()
            }
        }

    @ParameterizedTest
    @ValueSource(strings = ["capture", "provider", "listener"])
    fun `a shared opt-out still protects both routes after a restart`(origin: String) = runBlocking {
        withProvider { upstream ->
            val base = topology(upstream).replace(Regex("""trace(RetentionDays|MaxBodyChars) = "\d+""""), "")
            val owner = if (origin == "listener") "heads" else "providers"
            val policy = "[$owner.box.overrides]"
            val optedOut = base.replace(policy, "$policy\ntrace = \"false\"")
            val sibling = """
                [heads.sibling]
                provider = "box"
                port = ${TestPorts.reserve()}
                discovery_prefix = "claude-sibling--"
                pinned_model = "chat"
            """.trimIndent()
            Files.writeString(config, (if (origin == "capture") base else optedOut) + "\n" + sibling)
            if (origin == "capture") {
                running {
                    disable("box")
                    assertEquals("false", get("sibling/capture").text("enabled"))
                }
            }
            running {
                turn(gateway = true)
                turn(gateway = false)
                assertEquals("false", get("box/capture").text("enabled"))
                assertEquals("false", get("providers.box/capture").text("enabled"))
                assertEquals((origin == "listener").toString(), get("sibling/capture").text("enabled"))
                assertEquals("0", get("box/trace/kept").text("records"))
                assertEquals("0", get("providers.box/trace/kept").text("records"))
            }
        }
    }

    @ParameterizedTest
    @ValueSource(booleans = [true, false])
    fun `removing the listener or its last split setting preserves gateway history`(removeHead: Boolean) = runBlocking {
        withProvider { upstream ->
            val split = topology(upstream)
            Files.writeString(config, split)
            lateinit var id: String
            lateinit var old: String
            running {
                turn(gateway = false)
                turn(gateway = true)
                old = read("box").text("turn")
                id = read("providers.box").text("turn")
            }
            val merged = if (removeHead) split.substringBefore("[heads.box]") else split
            Files.writeString(config, merged.replace(Regex("""trace(RetentionDays|MaxBodyChars) = "\d+""""), ""))
            running {
                get("box/trace?turn=$id")
                assertEquals(id, read("providers.box").text("turn"))
                assertTrue(get("providers.box/trace/kept").text("records").toInt() > 0)
                if (removeHead) {
                    assertEquals(old, read("heads.box").text("turn"))
                    assertTrue(get("heads.box/trace/kept").text("records").toInt() > 0)
                    val purge = client.delete("$api/heads.box/trace/kept") {
                        header("Authorization", "Bearer $management")
                    }
                    assertEquals(200, purge.status.value, purge.bodyAsText())
                    assertEquals("0", get("heads.box/trace/kept").text("records"))
                    assertEquals(id, read("box").text("turn"))
                    assertTrue(get("box/trace/kept").text("records").toInt() > 0)
                    val deleted = client.delete("$api/box/trace/kept") {
                        header("Authorization", "Bearer $management")
                    }
                    assertEquals(200, deleted.status.value, deleted.bodyAsText())
                    assertEquals("0", get("providers.box/trace/kept").text("records"))
                }
            }
        }
    }

    @ParameterizedTest
    @ValueSource(strings = ["box", "providers.box"])
    fun `turning one split route off leaves the other recording after restart`(owner: String) = runBlocking {
        withProvider { upstream ->
            Files.writeString(config, topology(upstream))
            running { disable(owner) }
            running {
                for (key in listOf("box", "providers.box")) {
                    assertEquals((key != owner).toString(), get("$key/capture").text("enabled"), key)
                }
                turn(gateway = true)
                turn(gateway = false)
                val other = if (owner == "box") "providers.box" else "box"
                assertEquals("0", get("$owner/trace/kept").text("records"), "$owner is off, so it kept neither turn")
                val kept = trace(other, "--last", "9", "--json").map { Json.parseToJsonElement(it).jsonObject }
                assertEquals(1, kept.mapNotNull { it["turn"] }.distinct().size, "$other kept its own turn alone: $kept")
                val said = read(other).getValue("client").jsonObject.text("body")
                assertEquals(other == "box", "listener-message" in said, "$other: $said")
            }
        }
    }

    @ParameterizedTest
    @ValueSource(booleans = [true, false])
    fun `a single old policy still caps and expires both routes`(onProvider: Boolean) = runBlocking {
        withProvider { upstream ->
            val base = topology(upstream).replace(Regex("""trace(RetentionDays|MaxBodyChars) = "\d+""""), "")
            val owner = if (onProvider) "providers" else "heads"
            val policy = "[$owner.box.overrides]"
            val limits = "$policy\ntraceRetentionDays = \"2\"\ntraceMaxBodyChars = \"32\""
            Files.writeString(config, base.replace(policy, limits))
            running {
                turn(gateway = false)
                turn(gateway = true)
                for (key in listOf("box", "providers.box")) {
                    assertEquals("2", get("$key/trace/kept").text("kept_days"))
                    assertEquals(32, read(key).getValue("client").jsonObject.text("body").length)
                }
            }
        }
    }

    // GOOD TEST: it caught a real mistake (Nov 28 to Dec 28, 2026).
    @Test
    fun `repeating a provider purge never switches to the detached listener`() = runBlocking {
        withProvider { upstream ->
            val split = topology(upstream)
            Files.writeString(config, split)
            running {
                turn(gateway = false)
                turn(gateway = true)
            }
            Files.writeString(config, split.substringBefore("[heads.box]"))
            running {
                val listener = read("heads.box").text("turn")
                repeat(2) { trace("box", "--purge") }
                assertEquals("0", get("providers.box/trace/kept").text("records"))
                assertEquals(listener, read("heads.box").text("turn"))
            }
            running {
                assertTrue(get("heads.box/trace/kept").text("records").toInt() > 0)
                assertEquals("0", get("box/trace/kept").text("records"))
            }
        }
    }

    // GOOD TEST: it caught a real mistake (Nov 28 to Dec 28, 2026).
    @Test
    fun `activity finds a direct turn by the shared key`() = runBlocking {
        withProvider { upstream ->
            Files.writeString(config, topology(upstream).replace("\"32\"", "\"4096\""))
            running {
                turn(gateway = false)
                turn(gateway = true)
                val direct = read("providers.box").text("turn")
                val hits = get("box/trace/search?q=gateway-message").getValue("hits").jsonArray
                assertEquals(listOf(direct), hits.map { it.jsonObject.text("turn") })
            }
        }
    }

    // GOOD TEST: it caught a real mistake (Nov 28 to Dec 28, 2026).
    @Test
    fun `activity reports a deleted gateway turn without losing the listener`() = runBlocking {
        withProvider { upstream ->
            Files.writeString(config, topology(upstream))
            running {
                turn(gateway = false)
                turn(gateway = true)
                val direct = read("providers.box").text("turn")
                val listener = read("box").text("turn")
                val removed = client.delete("$api/providers.box/trace/kept") {
                    header("Authorization", "Bearer $management")
                }
                assertEquals(200, removed.status.value, removed.bodyAsText())
                val missing = client.get("$api/box/trace?turn=$direct") {
                    header("Authorization", "Bearer $management")
                }
                assertEquals(400, missing.status.value)
                assertEquals("trace_deleted", Json.parseToJsonElement(missing.bodyAsText()).jsonObject.text("code"))
                get("box/trace?turn=$listener")
            }
        }
    }
}

internal class GatewayTracePolicyTest : GatewayTraceSupport() {
    @ParameterizedTest
    @ValueSource(strings = ["box", "sibling", "shared", "reset", "capture"])
    fun `command edits preserve the gateway privacy policy without making it a sibling default`(edit: String) =
        runBlocking {
            withProvider { upstream ->
                val listener = topology(upstream)
                    .replace(Regex("""trace(RetentionDays|MaxBodyChars) = "\d+""""), "")
                    .replace("[heads.box.overrides]", "[heads.box.overrides]\ntrace = \"false\"")
                val sibling = """
                    traceRetentionDays = "2"
                    traceMaxBodyChars = "32"
                    [heads.sibling]
                    provider = "box"
                    port = ${TestPorts.reserve()}
                    discovery_prefix = "claude-sibling--"
                    pinned_model = "chat"
                """.trimIndent()
                Files.writeString(config, listener + "\n" + sibling)
                val target = if (edit == "sibling") "sibling" else "box"
                var snapshots = emptyMap<String, Map<String, String>>()
                running {
                    val before = settings()
                    when (edit) {
                        "shared" -> change(target, """{"maxInflight":"3"}""")
                        "reset" -> {
                            change(target, """{"maxInflight":"3","projectsFolders":"/tmp/box"}""")
                            change(target, """{"maxInflight":null,"projectsFolders":null}""")
                        }
                        else -> change(target, """{"projectsFolders":"/tmp/box"}""")
                    }
                    if (edit == "capture") disable("box")
                    snapshots = settings()
                    assertSettings(edit, target, before, snapshots)
                    assertEquals("false", get("providers.box/capture").text("enabled"))
                }
                running {
                    assertEquals(snapshots, settings())
                    turn(gateway = true)
                    assertEquals("0", get("providers.box/trace/kept").text("records"))
                }
            }
        }

    private fun assertSettings(
        edit: String,
        target: String,
        before: Map<String, Map<String, String>>,
        snapshots: Map<String, Map<String, String>>,
    ) {
        val direct = snapshots.getValue("providers.box")
        assertEquals("false", direct["trace"])
        assertEquals("2", direct["traceRetentionDays"])
        assertEquals("32", direct["traceMaxBodyChars"])
        assertEquals("true", snapshots.getValue("sibling")["trace"])
        for ((key, old) in before) {
            val expected = when {
                edit == "shared" -> old + ("maxInflight" to "3")
                key == target && edit != "reset" -> old + ("projectsFolders" to "/tmp/box")
                else -> old
            }
            assertEquals(expected, snapshots.getValue(key), key)
        }
    }

    private suspend fun settings(): Map<String, Map<String, String>> {
        val fields = listOf("trace", "traceRetentionDays", "traceMaxBodyChars", "projectsFolders", "maxInflight")
        return listOf("box", "providers.box", "sibling").associateWith { key ->
            val reply = client.get("http://127.0.0.1:$control/api/config?head=$key") {
                header("Authorization", "Bearer $management")
            }
            assertEquals(200, reply.status.value)
            val effective = Json.parseToJsonElement(reply.bodyAsText()).jsonObject.getValue("effective").jsonObject
            fields.associateWith { effective.text(it) }
        }
    }

    private suspend fun change(head: String, body: String) {
        val reply = client.patch("http://127.0.0.1:$control/api/config?head=$head") {
            header("Authorization", "Bearer $management")
            header("Content-Type", "application/json")
            setBody(body)
        }
        assertEquals(200, reply.status.value, reply.bodyAsText())
    }

    // GOOD TEST: it caught a real mistake (Nov 28 to Dec 28, 2026).
    @Test
    fun `wire taps stay with their route even when trace stores are shared`() = runBlocking {
        withProvider { upstream ->
            val base = topology(upstream).replace(Regex("""trace(RetentionDays|MaxBodyChars) = "\d+""""), "")
            val listener = base.replace("[heads.box.overrides]", "[heads.box.overrides]\nwireTap = \"20\"")
            Files.writeString(config, listener)
            running {
                assertEquals("20", get("box/wire").text("keep"))
                val off = client.get("$api/providers.box/wire") { header("Authorization", "Bearer $management") }
                assertEquals(409, off.status.value)
                assertTrue("[providers.box.overrides]" in off.bodyAsText())
            }
            val both = listener.replace("[providers.box.overrides]", "[providers.box.overrides]\nwireTap = \"4\"")
            Files.writeString(config, both)
            running {
                assertEquals("20", get("box/wire").text("keep"))
                assertEquals("4", get("providers.box/wire").text("keep"))
            }
        }
    }

    private suspend fun retention(owner: String): String {
        val reply = client.put("$api/$owner/capture") {
            header("Authorization", "Bearer $management")
            header("Content-Type", "application/json")
            setBody("""{"enabled":true,"retention_days":7}""")
        }
        val body = reply.bodyAsText()
        assertEquals(200, reply.status.value, body)
        return Json.parseToJsonElement(body).jsonObject.text("retention_days")
    }

    @Test
    fun `editing a sibling leaves the gateway and same-key listener opted out`() = runBlocking {
        withProvider { upstream ->
            val sibling = """
                trace = "false"
                [heads.sibling]
                provider = "box"
                port = ${TestPorts.reserve()}
                discovery_prefix = "claude-sibling--"
                pinned_model = "chat"
            """.trimIndent()
            Files.writeString(config, topology(upstream) + "\n" + sibling)
            running {
                assertEquals("false", get("providers.box/capture").text("enabled"))
                assertEquals("7", retention("sibling"))
                assertEquals("false", get("providers.box/capture").text("enabled"))
                assertEquals("6", get("providers.box/capture").text("retention_days"))
            }
            running {
                assertEquals("true", get("sibling/capture").text("enabled"))
                assertEquals("7", get("sibling/capture").text("retention_days"))
                assertEquals("false", get("box/capture").text("enabled"))
                assertEquals("false", get("providers.box/capture").text("enabled"))
                turn(gateway = true)
                assertEquals("0", get("providers.box/trace/kept").text("records"))
            }
        }
    }

    @Test
    fun `a command can change its own retention while inheriting capture`() = runBlocking {
        withProvider { upstream ->
            Files.writeString(config, topology(upstream).replace("[heads.box", "[heads.other"))
            running {
                assertEquals("7", retention("other"))
                assertEquals("7", get("other/capture").text("retention_days"))
                assertEquals("6", get("box/capture").text("retention_days"))
            }
        }
    }

    @ParameterizedTest
    @ValueSource(strings = ["box", "providers.box"])
    fun `split capture edits leave the other route following history`(owner: String) = runBlocking {
        withProvider { upstream ->
            val other = if (owner == "box") "providers.box" else "box"
            val base = topology(upstream).replace(Regex("""traceRetentionDays = "\d+""""), "")
            Files.writeString(config, "[defaults]\nhistoryRetentionDays = \"forever\"\n$base")
            running {
                assertEquals("7", retention(owner))
                assertEquals(Int.MAX_VALUE.toString(), get("$other/capture").text("retention_days"))
            }
            val saved = Files.readString(config)
            assertFalse(Int.MAX_VALUE.toString() in saved)
            Files.writeString(config, saved.replace("forever", "30"))
            running {
                assertEquals("30", get("$other/capture").text("retention_days"))
                assertEquals("7", get("$owner/capture").text("retention_days"))
            }
        }
    }
}
