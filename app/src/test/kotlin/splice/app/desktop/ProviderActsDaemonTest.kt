// control-acts-by-provider (Nov 30, 2026): one real daemon with no `[heads.*]` block, every turn through the door. A
// person on 0.7.0 never sees a head, so the console and the CLI name a provider by its key, and every act the control
// plane offers has to answer for that key on the runtime that serves the provider's turns. Before this, each one
// answered 404 "unknown head": a running turn could not be stopped, its trace and logs could not be read, and a
// provider's logins could not be ordered or switched. A name nothing serves is still unknown, and starting, stopping
// or restarting stays a head's: a provider's runtime stops with the daemon, never from a page.
//
// A provider's runtime carries every session's turns to it, so a login's change never closes it: a sign-in again lifts
// that one login's hold and nothing else, and a remove or rename, which the running provider could not follow, is
// refused with nothing touched. A turn past its first byte is not sent again by Claude Code when it is cut, so these
// run while one streams, and it has to finish.
package splice.app.desktop

import io.ktor.client.HttpClient
import io.ktor.client.engine.cio.CIO
import io.ktor.client.request.delete
import io.ktor.client.request.get
import io.ktor.client.request.header
import io.ktor.client.request.post
import io.ktor.client.request.put
import io.ktor.client.request.request
import io.ktor.client.request.setBody
import io.ktor.client.statement.bodyAsText
import io.ktor.http.HttpMethod
import kotlinx.coroutines.async
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.boolean
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import splice.accounts.signin.ConsoleAccounts
import splice.app.Daemon
import splice.app.auth.ConsoleAccountsImpl
import splice.app.auth.ConsoleAccountsTopology
import splice.app.auth.LoginFlow
import splice.app.auth.LoginSessions
import splice.app.auth.SignInResult
import splice.core.auth.RefreshAttempt
import splice.core.config.FileHeldKey
import splice.core.config.MgmtKey
import splice.core.config.StatePaths
import splice.core.testing.TestPorts
import splice.head.awaitListening
import splice.topology.TopologyLoader
import java.nio.file.Files
import java.nio.file.Path
import java.util.concurrent.CountDownLatch
import kotlin.time.Duration.Companion.milliseconds

class ProviderActsDaemonTest {
    private val client = HttpClient(CIO)
    private val json = Json { ignoreUnknownKeys = true }
    private val logged = java.util.concurrent.CopyOnWriteArrayList<String>()
    private val controlPort = TestPorts.reserve()
    private val headPort = TestPorts.reserve()
    private val solo = FormatProvider(Format.CHAT, "solo-1", "solo-ok")
    private val gamma = FormatProvider(Format.RESPONSES, "gamma-1", "gamma-ok")

    @TempDir
    lateinit var tmp: Path

    private val statePaths by lazy { StatePaths(baseOverride = tmp.resolve("state")) }
    private val terminal by lazy { FileHeldKey(statePaths.terminalKeyFile, "splice-terminal-", "claude", "", {}).get() }
    private val primaryFile by lazy { tmp.resolve("gamma-oauth.json") }
    private val poolDir by lazy { tmp.resolve("chatgpt-oauth").resolve(primaryFile.fileName.toString()) }

    @AfterEach
    fun down() {
        solo.holding?.countDown()
        gamma.midway?.countDown()
        listOf(solo, gamma).forEach(FormatProvider::stop)
        client.close()
    }

    @Test
    fun `a running turn on a provider with no head is listed and stopped by the provider's key`() = runBlocking {
        running {
            val held = CountDownLatch(1)
            solo.holding = held
            // streamed, as Claude Code sends every turn: only a streaming turn is listed live, on a head or a provider
            val turn = async { door(SOLO, stream = true) }
            val live = awaitLive("solo") { it.isNotEmpty() }
            val id = live.single().str("id")

            val stopped = post("/api/heads/solo/turns/$id/stop", "")
            assertEquals(200, stopped.first, "the provider's running turn is stopped by its key: ${stopped.second}")
            withTimeout(WAIT_MS) { turn.await() }
            assertTrue(awaitLive("solo") { it.isEmpty() }.isEmpty(), "the stopped turn is no longer live")
            held.countDown()
            solo.holding = null

            val gone = post("/api/heads/solo/turns/$id/stop", "")
            assertEquals(404, gone.first, "a turn that ended is not found: ${gone.second}")
            // another session's: the stopped session's re-send of the same request is refused for a while, by design
            assertEquals(200, door(SOLO, session = "next").first, "the provider serves its next turn")
        }
    }

    @Test
    fun `a provider's trace, capture setting and logs are read by its key, and a name nothing serves is unknown`() =
        runBlocking {
            running {
                val (status, body) = door(SOLO)
                assertEquals(200, status, body)

                val hit = awaitHit("solo", "solo-ok")
                val read = get("/api/heads/solo/trace?turn=${hit.str("turn")}")
                assertEquals(200, read.first, "its traced turn reads by its key: ${read.second}")
                assertTrue("solo-ok" in read.second, read.second)

                val capture = get("/api/heads/solo/capture")
                assertEquals(200, capture.first, capture.second)
                val setting = json.parseToJsonElement(capture.second).jsonObject
                assertEquals("true", setting.str("enabled"))
                assertEquals("3", setting.str("retention_days"), "the provider's own layer is the one reported")

                val logs = get("/api/logs/solo")
                assertEquals(200, logs.first, logs.second)
                assertEquals("solo", json.parseToJsonElement(logs.second).jsonObject.str("key"))

                assertEquals(404, get("/api/logs/nobody").first, "a name nothing serves is unknown")
                assertEquals(404, get("/api/auth/nobody/order").first, "a name nothing serves is unknown")
                assertEquals(400, get("/api/heads/nobody/turns/live").first, "the live read's own unknown answer")
            }
        }

    @Test
    fun `a provider's logins are ordered and switched by its key`() = runBlocking {
        running {
            val order = get("/api/auth/gamma/order")
            assertEquals(200, order.first, "a provider's login order reads by its key: ${order.second}")
            val labels = json.parseToJsonElement(order.second).jsonObject.labels("effective_order")
            assertEquals(3, labels.size, "its own login and the two beside it: $labels")

            val reversed = labels.reversed()
            val set = put("/api/auth/gamma/order", orderBody(reversed))
            assertEquals(200, set.first, set.second)
            assertEquals(reversed, json.parseToJsonElement(set.second).jsonObject.labels("effective_order"))

            val switched = post("/api/auth/gamma/switch", """{"label":"${labels.last()}"}""")
            assertEquals(200, switched.first, "a provider's login is switched by its key: ${switched.second}")
        }
    }

    @Test
    fun `starting, stopping and restarting stay a head's, and the provider goes on serving`() = runBlocking {
        running {
            for (action in listOf("start", "stop", "restart")) {
                assertEquals(404, post("/api/heads/solo/$action", "").first, "$action is a head's, not a provider's")
            }
            assertEquals(200, door(SOLO).first, "the provider still serves")
        }
    }

    @Test
    fun `a sign-in and a remove leave a streaming turn to finish, and lift only the login signed in again`() =
        runBlocking {
            running(accounts = scriptedSignIn()) {
                val ordered = put("/api/auth/gamma/order", orderBody(listOf("spare", "primary", "work")))
                assertEquals(200, ordered.first, ordered.second)

                // the provider refuses two logins, so a turn is held off both and is served on the third
                gamma.refusedTokens = setOf(SPARE_TOKEN, PRIMARY_TOKEN)
                assertEquals(200, door(GAMMA, session = "session-a").first)
                assertEquals(WORK_TOKEN, lastToken(), "both refused logins are held, the third serves")
                gamma.refusedTokens = emptySet()

                // a turn past its first byte, which Claude Code would not send again if it were cut
                val midway = CountDownLatch(1)
                gamma.midway = midway
                val streaming = async { door(GAMMA, stream = true, session = "session-b") }
                awaitLive("gamma") { turns -> turns.any { it.getValue("seen_output").jsonPrimitive.boolean } }

                // the provider's page signs in its first login again, with no label
                val started = post("/api/auth/gamma/login", "{}")
                assertEquals(200, started.first, started.second)
                val landed = awaitLogin("gamma", json.parseToJsonElement(started.second).jsonObject.str("id"))
                assertEquals("signed_in", landed, "signed in, and nothing restarted for it")

                val removed = delete("/api/auth/gamma/accounts/spare")
                assertEquals(400, removed.first, "the running provider cannot drop it: ${removed.second}")
                assertTrue("not supported yet" in removed.second, removed.second)
                assertTrue(Files.exists(poolDir.resolve("spare.json")), "the refused remove touched nothing")
                val renamed = patch("/api/auth/gamma/accounts/work", """{"label":"other"}""")
                assertEquals(400, renamed.first, "a rename is refused the same way: ${renamed.second}")

                midway.countDown()
                gamma.midway = null
                val (status, body) = withTimeout(WAIT_MS) { streaming.await() }
                assertEquals(200, status, body)
                assertTrue("gamma-ok" in body && "message_stop" in body, "the streaming turn finished: $body")

                assertEquals(200, door(GAMMA, session = "session-c").first)
                assertEquals(
                    PRIMARY_TOKEN_AGAIN,
                    lastToken(),
                    "a new session reaches the login signed in again, and passes over the other held login",
                )
                assertEquals(200, door(GAMMA, session = "session-a").first)
                assertEquals(WORK_TOKEN, lastToken(), "a session already on a login stays on it")
            }
        }

    @Test
    fun `a provider's pinned login is kept across a restart`() = runBlocking {
        running {
            val switched = post("/api/auth/gamma/switch", """{"label":"work"}""")
            assertEquals(200, switched.first, switched.second)
            assertEquals(200, door(GAMMA, session = "before").first)
            assertEquals(WORK_TOKEN, lastToken(), "the pinned login serves")
        }
        running {
            assertEquals(200, door(GAMMA, session = "after").first)
            assertEquals(WORK_TOKEN, lastToken(), "the next daemon puts the provider's pin back")
        }
    }

    @Test
    fun `a command login renews its provider and not an identically configured namesake`() = runBlocking {
        val marker = tmp.resolve("signed-in")
        val provider = """
            dialect = "openai-chat"
            base_url = "${solo.baseUrl}"
            auth.kind = "command"
            auth.login_command = "touch '$marker'"
            auth.credential_command = "test -f '$marker' && echo synthetic"
            models = [{ id = "solo-1", context_window = 200000 }]
        """.trimIndent()
        val config = """
            [daemon]
            control_port = $controlPort
            [providers.a]
            $provider
            [providers.b]
            $provider
            [heads.a]
            provider = "b"
            port = $headPort
            discovery_prefix = "a--"
            pinned_model = "solo-1"
            [heads.other]
            provider = "a"
            port = ${TestPorts.reserve()}
            discovery_prefix = "other--"
            pinned_model = "solo-1"
        """.trimIndent()
        val topology = TopologyLoader.parse(config)
        val accounts = ConsoleAccountsImpl(topologies = ConsoleAccountsTopology { topology })
        running(config, accounts) {
            suspend fun signedIn(): Set<String> {
                val auth = json.parseToJsonElement(get("/api/auth").second).jsonObject
                return auth.filterValues { it.jsonObject.getValue("present").jsonPrimitive.boolean }.keys
            }

            assertEquals(emptySet<String>(), signedIn())
            val start = post("/api/auth/a/login", "{}")
            assertEquals(200, start.first)
            assertEquals("signed_in", awaitLogin("a", json.parseToJsonElement(start.second).jsonObject.str("id")))
            assertEquals(setOf("a"), signedIn(), "only the head on provider b should be signed in")
        }
    }

    @Test
    fun `a provider's key is reached ahead of a head's command of the same name`() = runBlocking {
        val relay = """
            [heads.relay]
            provider = "gamma"
            port = $headPort
            discovery_prefix = "claude-relay--"
            pinned_model = "gamma-1"
            claude = { command = "solo" }
            [heads.relay.overrides]
            traceRetentionDays = "9"
        """.trimIndent()
        // each answers with its own config layer, so the setting read says which one a name reached
        running(toml = "${toml()}\n$relay\n") {
            assertEquals("3", retention("solo"), "the provider, not the head whose command it is")
            assertEquals("9", retention("relay"), "the head by its own key")
        }
    }

    // The console names Claude's card `claude` when it finds no Claude provider to name, and Sign out sends no target
    // for a login with no native place. On an install with no head, the first answered 404 and the second 409 "names
    // a native login place", which it never did.
    @Test
    fun `a Claude provider with no head answers to claude, and Sign out with no target removes its account`() =
        runBlocking {
            val account = statePaths.stateDir.resolve("claude-accounts").resolve(CLAUDE).resolve("work")
            Files.createDirectories(account)
            Files.writeString(
                account.resolve(".credentials.json"),
                """{"claudeAiOauth":{"accessToken":"synthetic-work","refreshToken":"r","expiresAt":4000000000000}}""",
            )
            val claude = """
                [providers.$CLAUDE]
                dialect = "anthropic-passthrough"
                base_url = "http://127.0.0.1:9"
                auth = { kind = "client" }
                [[providers.$CLAUDE.models]]
                id = "claude-x"
                context_window = 200000
                [providers.$CLAUDE.overrides]
                traceRetentionDays = "5"
            """.trimIndent()
            val full = "${toml()}\n$claude\n"
            // the console's account port reads the same splice.toml the daemon runs, as an installed splice does
            val parsed = TopologyLoader.parse(full)
            val accounts = ConsoleAccountsImpl(LoginSessions(), topologies = ConsoleAccountsTopology { parsed })
            running(toml = full, accounts = accounts) {
                assertEquals("5", retention("claude"), "`claude` reaches the provider forwarding Claude Code's login")
                val signedOut = delete("/api/auth/claude/accounts/work")
                assertEquals(200, signedOut.first, signedOut.second)
                assertTrue(!Files.exists(account), "the account is removed")
                assertEquals(404, get("/api/logs/nobody").first, "a name nothing serves is still unknown")
            }
        }

    /** The trace retention [name]'s capture setting reads, from the config layer of what [name] reached. */
    private suspend fun retention(name: String): String {
        val (status, body) = get("/api/heads/$name/capture")
        assertEquals(200, status, body)
        return json.parseToJsonElement(body).jsonObject.str("retention_days")
    }

    private suspend fun awaitLive(key: String, done: (List<JsonObject>) -> Boolean): List<JsonObject> =
        withTimeout(WAIT_MS) {
            var turns = live(key)
            while (!done(turns)) {
                delay(POLL)
                turns = live(key)
            }
            turns
        }

    private suspend fun live(key: String): List<JsonObject> {
        val (status, body) = get("/api/heads/$key/turns/live")
        assertEquals(200, status, "a provider's live turns read by its key: $body")
        return json.parseToJsonElement(body).jsonObject.getValue("turns").jsonArray.map { it.jsonObject }
    }

    /** The state sign-in [id] on [key] ends in. */
    private suspend fun awaitLogin(key: String, id: String): String = withTimeout(WAIT_MS) {
        var state = ""
        while (state !in setOf("signed_in", "live_after_restart", "restarting", "failed")) {
            delay(POLL)
            val (status, body) = get("/api/auth/$key/login/$id")
            assertEquals(200, status, body)
            state = json.parseToJsonElement(body).jsonObject.str("state")
        }
        state
    }

    /** The newest trace hit for [text] on [key], once the turn's record is written. */
    private suspend fun awaitHit(key: String, text: String): JsonObject = withTimeout(WAIT_MS) {
        var hit: JsonObject? = null
        while (hit == null) {
            val (status, body) = get("/api/heads/$key/trace/search?q=$text")
            assertEquals(200, status, "a provider's trace is searched by its key: $body")
            hit = json.parseToJsonElement(body).jsonObject.getValue("hits").jsonArray.firstOrNull()?.jsonObject
            if (hit == null) delay(POLL)
        }
        hit
    }

    /** The credential the gamma provider's newest turn was sent with. */
    private fun lastToken(): String? {
        val auth = gamma.turns.last().headers["authorization"].orEmpty()
        return listOf(PRIMARY_TOKEN_AGAIN, PRIMARY_TOKEN, SPARE_TOKEN, WORK_TOKEN).firstOrNull { it in auth }
    }

    private fun orderBody(labels: List<String>) = labels.joinToString(",", "{\"order\":[", "]}") { "\"$it\"" }

    private fun JsonObject.labels(key: String): List<String> = getValue(key).jsonArray.map { it.jsonPrimitive.content }

    private fun JsonObject.str(key: String): String = getValue(key).jsonPrimitive.content

    private suspend fun door(
        selector: String,
        stream: Boolean = false,
        session: String = "provider-acts",
    ): Pair<Int, String> {
        val response = client.post("http://127.0.0.1:$controlPort/door/v1/messages") {
            header("Authorization", "Bearer $terminal")
            header("Content-Type", "application/json")
            header("x-claude-code-session-id", session)
            val messages = """[{"role":"user","content":"hello"}]"""
            setBody("""{"model":"$selector","stream":$stream,"max_tokens":64,"messages":$messages}""")
        }
        return response.status.value to response.bodyAsText()
    }

    private suspend fun get(path: String): Pair<Int, String> {
        val response = client.get("http://127.0.0.1:$controlPort$path") { bearer() }
        return response.status.value to response.bodyAsText()
    }

    private suspend fun delete(path: String): Pair<Int, String> {
        val response = client.delete("http://127.0.0.1:$controlPort$path") { bearer() }
        return response.status.value to response.bodyAsText()
    }

    private suspend fun post(path: String, body: String): Pair<Int, String> {
        val response = client.post("http://127.0.0.1:$controlPort$path") {
            bearer()
            header("Content-Type", "application/json")
            setBody(body)
        }
        return response.status.value to response.bodyAsText()
    }

    private suspend fun put(path: String, body: String): Pair<Int, String> {
        val response = client.put("http://127.0.0.1:$controlPort$path") {
            bearer()
            header("Content-Type", "application/json")
            setBody(body)
        }
        return response.status.value to response.bodyAsText()
    }

    private suspend fun patch(path: String, body: String): Pair<Int, String> {
        val response = client.request("http://127.0.0.1:$controlPort$path") {
            method = HttpMethod.Patch
            bearer()
            header("Content-Type", "application/json")
            setBody(body)
        }
        return response.status.value to response.bodyAsText()
    }

    private fun io.ktor.client.request.HttpRequestBuilder.bearer() {
        header("Authorization", "Bearer ${MgmtKey(statePaths).get()}")
    }

    private suspend fun <T> running(
        toml: String = toml(),
        accounts: ConsoleAccounts? = null,
        checks: suspend () -> T,
    ): T {
        val daemon = Daemon(
            topology = TopologyLoader.parse(toml),
            statePaths = statePaths,
            log = { logged.add(it) },
            refreshCall = { _, _ -> RefreshAttempt.Denied("test-denied") },
        )
        daemon.traceStores = gatewayTraceStores(statePaths)
        daemon.accounts = accounts
        daemon.start()
        runCatching { awaitListening(controlPort) }
            .getOrElse { throw AssertionError("${it.message}; daemon log:\n${logged.joinToString("")}", it) }
        try {
            return checks()
        } finally {
            solo.holding?.countDown()
            gamma.midway?.countDown()
            daemon.stop()
        }
    }

    /** The console's sign-in, with the provider's own browser flow scripted: the person signs the first login in
     *  again, and the credential that lands on disk is a new one. */
    private fun scriptedSignIn(): ConsoleAccounts {
        val topology = TopologyLoader.parse(toml())
        val flow = LoginFlow { _, _ ->
            Files.writeString(primaryFile, chatgpt(PRIMARY_TOKEN_AGAIN, "acct-primary"))
            SignInResult.SignedIn()
        }
        return ConsoleAccountsImpl(LoginSessions(flow = flow), topologies = ConsoleAccountsTopology { topology })
    }

    /** Two providers and no head: an API-key one keeping three days of traces in its own layer, and a ChatGPT sign-in
     *  with two more logins filed beside its first. */
    private fun toml(): String {
        val key = tmp.resolve("solo.json").also { Files.writeString(it, """{"api_key":"solo-secret-key"}""") }
        if (!Files.exists(primaryFile)) Files.writeString(primaryFile, chatgpt(PRIMARY_TOKEN, "acct-primary"))
        Files.createDirectories(poolDir)
        Files.writeString(poolDir.resolve("work.json"), chatgpt(WORK_TOKEN, "acct-work", label = "work"))
        Files.writeString(poolDir.resolve("spare.json"), chatgpt(SPARE_TOKEN, "acct-spare", label = "spare"))
        return """
            [daemon]
            control_port = $controlPort
            [providers.solo]
            dialect = "openai-chat"
            base_url = "${solo.baseUrl}"
            auth = { kind = "api-key", file = "${key.toString().replace("\\", "/")}" }
            [[providers.solo.models]]
            id = "solo-1"
            context_window = 200000
            [providers.solo.overrides]
            traceRetentionDays = "3"
            [providers.gamma]
            dialect = "openai-responses"
            base_url = "${gamma.baseUrl}"
            auth = { kind = "chatgpt-oauth", file = "${primaryFile.toString().replace("\\", "/")}" }
            [[providers.gamma.models]]
            id = "gamma-1"
            context_window = 200000
        """.trimIndent()
    }

    /** A ChatGPT sign-in; a [label]led one is filed in the pool, marked as the login it is (OAuthAccountFiles). */
    private fun chatgpt(token: String, account: String, label: String? = null): String {
        val filed = label?.let { """"splice_auth_kind":"chatgpt-oauth","splice_account_label":"$it",""" }.orEmpty()
        return """{$filed"tokens":{"access_token":"$token","refresh_token":"r","account_id":"$account"}}"""
    }
}

private const val SOLO = "claude-solo--solo-1"
private const val GAMMA = "claude-gamma--gamma-1"

// the Claude provider's own key, which is not the `claude` a person types
private const val CLAUDE = "anthropic"
private const val PRIMARY_TOKEN = "gamma-primary-token"
private const val PRIMARY_TOKEN_AGAIN = "gamma-primary-again-token"
private const val WORK_TOKEN = "gamma-work-token"
private const val SPARE_TOKEN = "gamma-spare-token"
private const val WAIT_MS = 20_000L
private val POLL = 50.milliseconds
