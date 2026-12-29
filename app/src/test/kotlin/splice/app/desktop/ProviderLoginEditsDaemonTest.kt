// A provider served with no [heads] block follows its login files live: adding, removing and renaming a login changes
// the running provider at once, and its Console rows are the provider's own with live edit targets.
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
import kotlinx.serialization.json.contentOrNull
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
import splice.app.DaemonStartup
import splice.auth.ConsoleAccountsImpl
import splice.auth.ConsoleAccountsTopology
import splice.auth.LoginFlow
import splice.auth.LoginSessions
import splice.auth.SignInResult
import splice.core.auth.RefreshAttempt
import splice.core.testing.TestPorts
import splice.core.usage.PlanLimit
import splice.head.awaitListening
import splice.storage.config.FileHeldKey
import splice.storage.config.MgmtKey
import splice.storage.config.StatePaths
import splice.topology.TopologyLoader
import splice.upstream.retry.FileProviderHoldStore
import splice.upstream.retry.ProviderHold
import java.nio.file.Files
import java.nio.file.Path
import java.util.concurrent.CountDownLatch
import kotlin.time.Duration.Companion.milliseconds

class ProviderLoginEditsDaemonTest {
    private val client = HttpClient(CIO)
    private val json = Json { ignoreUnknownKeys = true }
    private val logged = java.util.concurrent.CopyOnWriteArrayList<String>()
    private val controlPort = TestPorts.reserve()
    private val gamma = FormatProvider(Format.RESPONSES, "gamma-1", "gamma-ok")

    /** Another provider's block in splice.toml, when a test serves two. */
    private var neighbor = ""

    @TempDir
    lateinit var tmp: Path

    private val statePaths by lazy { StatePaths(baseOverride = tmp.resolve("state")) }
    private val terminal by lazy { FileHeldKey(statePaths.terminalKeyFile, "splice-terminal-", "claude", "", {}).get() }
    private val primaryFile by lazy { tmp.resolve("gamma-oauth.json") }
    private val poolDir by lazy { tmp.resolve("chatgpt-oauth").resolve(primaryFile.fileName.toString()) }

    @AfterEach
    fun down() {
        gamma.midway?.countDown()
        gamma.stop()
        client.close()
    }

    // GOOD TEST: it caught a real mistake (Nov 28 to Dec 28, 2026).
    @Test
    fun `a sign-in, remove and rename leave a streaming turn to finish and change the running provider at once`() =
        runBlocking {
            running(accounts = scriptedSignIn()) {
                primeHeldLogins()
                // a turn past its first byte, which Claude Code would not send again if it were cut
                val midway = CountDownLatch(1)
                gamma.midway = midway
                val streaming = async { door(SELECTOR, stream = true, session = "session-b") }
                awaitLive("gamma") { turns -> turns.any { it.getValue("seen_output").jsonPrimitive.boolean } }

                signInPrimaryAgain()
                val before = gammaRows()
                assertProviderRows(before)
                assertSharedPrimaryRefusal()
                removeSpareLogin()
                renameWorkLogin()
                midway.countDown()
                gamma.midway = null
                val (status, body) = withTimeout(WAIT_MS) { streaming.await() }
                assertEquals(200, status, body)
                assertTrue("gamma-ok" in body && "message_stop" in body, "the streaming turn finished: $body")

                assertTurnsFollowEdits()
                addFreshLogin()
            }
        }

    @Test
    fun `a hold an earlier splice named by a hyphen is kept for its login and never lent to another`() = runBlocking {
        val file = tmp.resolve("neighbor-oauth.json").toString().replace("\\", "/")
        neighbor = """
            [providers.gamma-spare]
            dialect = "openai-responses"
            base_url = "${gamma.baseUrl}"
            auth = { kind = "chatgpt-oauth", file = "$file" }
            [[providers.gamma-spare.models]]
            id = "gamma-2"
            context_window = 200000
        """.trimIndent()
        val spent = ProviderHold(null, PlanLimit("five_hour", System.currentTimeMillis() / 1_000L + 7_200L))
        val neighborHold = statePaths.stateDir.resolve("gamma-spare-provider-hold.json")
        listOf(statePaths.stateDir.resolve("gamma-work-provider-hold.json"), neighborHold).forEach { file ->
            FileProviderHoldStore(file) { logged.add(it) }.save(spent)
        }

        running(accounts = scriptedSignIn()) {
            assertEquals(200, put("/api/auth/gamma/order", orderBody(listOf("work", "spare", "primary"))).first)
            assertEquals(200, door(SELECTOR, session = "session-upgraded").first)
            assertEquals(SPARE_TOKEN, lastToken(), "work is still held, and the other provider's hold is not spare's")

            val removed = delete("/api/auth/gamma/accounts/spare")

            assertEquals(200, removed.first, removed.second)
            assertEquals(spent, FileProviderHoldStore(neighborHold) { logged.add(it) }.load())
        }
    }

    /** The provider refuses two logins, so a turn is held off both and is served on the third. */
    private suspend fun primeHeldLogins() {
        val ordered = put("/api/auth/gamma/order", orderBody(listOf("spare", "primary", "work")))
        assertEquals(200, ordered.first, ordered.second)
        gamma.refusedTokens = setOf(SPARE_TOKEN, PRIMARY_TOKEN)
        assertEquals(200, door(SELECTOR, session = "session-a").first)
        assertEquals(WORK_TOKEN, lastToken(), "both refused logins are held, the third serves")
        gamma.refusedTokens = emptySet()
    }

    private suspend fun signInPrimaryAgain() {
        val started = post("/api/auth/gamma/login", "{}")
        assertEquals(200, started.first, started.second)
        val landed = awaitLogin("gamma", json.parseToJsonElement(started.second).jsonObject.str("id"))
        assertEquals("signed_in", landed, "signed in, and nothing restarted for it")
    }

    /** The console rows are the provider's own, with live edit targets: the added logins can be removed and renamed,
     *  and the primary login is still removable only when its file is splice's own (here shared). */
    private fun assertProviderRows(before: Map<String, JsonObject>) {
        val primary = before.getValue("primary")
        assertEquals("false", primary.str("can_remove"), "the shared auth.file keeps its refusal: $primary")
        assertEquals("true", primary.str("can_rename"), primary.toString())
        assertEquals("primary", primary.getValue("edit_target").jsonObject.str("id"))
        assertEquals(listOf("gamma"), primary.getValue("gateway_labels").jsonObject.keys.toList())
        assertTrue(primary.getValue("heads").jsonArray.isEmpty(), "the account row is a provider row: $primary")
        val spareRow = before.getValue("spare")
        assertEquals("true", spareRow.str("can_remove"), spareRow.toString())
        assertEquals("true", spareRow.str("can_rename"), spareRow.toString())
        assertEquals("spare", spareRow.getValue("edit_target").jsonObject.str("id"))
    }

    private suspend fun assertSharedPrimaryRefusal() {
        val refused = delete("/api/auth/gamma/accounts/primary")
        assertEquals(400, refused.first, "the shared auth.file keeps its refusal: ${refused.second}")
        assertTrue("shared" in refused.second, refused.second)
        assertTrue(Files.exists(primaryFile), "the refused primary removal touched nothing")
    }

    /** Asking again lifts spare's hold, and removing it takes it out of the live provider: no file, hold, row or
     *  choice. */
    private suspend fun removeSpareLogin() {
        val holdFile = statePaths.stateDir.resolve("gamma%spare-provider-hold-login.json")
        assertTrue(Files.exists(holdFile), "the refused spare login keeps its hold")
        val asked = post("/api/auth/gamma/ask", """{"label":"spare"}""")
        assertEquals(200, asked.first, asked.second)
        val removed = delete("/api/auth/gamma/accounts/spare")
        assertEquals(200, removed.first, removed.second)
        assertTrue(!Files.exists(poolDir.resolve("spare.json")), "spare's credential file is removed")
        assertTrue(!Files.exists(poolDir.resolve("spare-quota.json")), "spare's quota file is gone")
        assertTrue(!Files.exists(holdFile), "spare's hold is gone")
        val afterRemove = gammaRows()
        assertTrue("spare" !in afterRemove, "the removed login has no console row: $afterRemove")
        assertTrue("spare" !in orderLabels("gamma"), "the removed login is gone from the order")
    }

    private suspend fun renameWorkLogin() {
        val renamed = patch("/api/auth/gamma/accounts/work", """{"label":"other"}""")
        assertEquals(200, renamed.first, renamed.second)
        assertTrue(!Files.exists(poolDir.resolve("work.json")), "the old label's file is moved")
        assertTrue(Files.exists(poolDir.resolve("other.json")), "the renamed login is filed under its new label")
        val afterRename = gammaRows()
        assertTrue("work" !in afterRename, "the old label has no console row: $afterRename")
        val otherRow = afterRename.getValue("other")
        assertEquals("true", otherRow.str("can_remove"), otherRow.toString())
        assertEquals("other", otherRow.getValue("edit_target").jsonObject.str("id"))
    }

    private suspend fun assertTurnsFollowEdits() {
        // spare was unheld and first in the order: a turn now reaches the login signed in again instead
        assertEquals(200, door(SELECTOR, session = "session-after-remove").first)
        assertEquals(PRIMARY_TOKEN_AGAIN, lastToken(), "a turn no longer picks the removed login")
        val reordered = put("/api/auth/gamma/order", orderBody(listOf("other", "primary")))
        assertEquals(200, reordered.first, "the renamed login is selectable under its new label: ${reordered.second}")
        assertEquals(200, door(SELECTOR, session = "session-other").first)
        assertEquals(WORK_TOKEN, lastToken(), "the renamed login serves its turn under the new label")
    }

    private suspend fun addFreshLogin() {
        val added = post("/api/auth/gamma/login", """{"label":"fresh"}""")
        assertEquals(200, added.first, added.second)
        val fresh = awaitLogin("gamma", json.parseToJsonElement(added.second).jsonObject.str("id"))
        assertEquals("signed_in", fresh, "the new login is live without a restart")
        val freshRow = gammaRows().getValue("fresh")
        assertEquals("true", freshRow.str("can_remove"), freshRow.toString())
        assertEquals("fresh", freshRow.getValue("edit_target").jsonObject.str("id"))
        val withFresh = put("/api/auth/gamma/order", orderBody(listOf("fresh", "other", "primary")))
        assertEquals(200, withFresh.first, "the added login is selectable at once: ${withFresh.second}")
        assertEquals(200, door(SELECTOR, session = "session-fresh").first)
        assertEquals(FRESH_TOKEN, lastToken(), "the added login serves its turn")
    }

    /** The Console's account rows for the gateway's gamma provider, by label. */
    private suspend fun gammaRows(): Map<String, JsonObject> {
        val (status, body) = get("/api/accounts")
        assertEquals(200, status, body)
        return json.parseToJsonElement(body).jsonObject.getValue("accounts").jsonArray.map { it.jsonObject }
            .filter { row -> row["provider"]?.jsonPrimitive?.contentOrNull == "gamma" }
            .associateBy { row -> row.getValue("label").jsonPrimitive.content }
    }

    private suspend fun orderLabels(key: String): List<String> {
        val (status, body) = get("/api/auth/$key/order")
        assertEquals(200, status, body)
        return json.parseToJsonElement(body).jsonObject.labels("effective_order")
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

    /** The credential the gamma provider's newest turn was sent with. */
    private fun lastToken(): String? {
        val auth = gamma.turns.last().headers["authorization"].orEmpty()
        val tokens = listOf(PRIMARY_TOKEN_AGAIN, PRIMARY_TOKEN, SPARE_TOKEN, WORK_TOKEN, FRESH_TOKEN)
        return tokens.firstOrNull { it in auth }
    }

    private fun orderBody(labels: List<String>) = labels.joinToString(",", "{\"order\":[", "]}") { "\"$it\"" }

    private fun JsonObject.labels(key: String): List<String> = getValue(key).jsonArray.map { it.jsonPrimitive.content }

    private fun JsonObject.str(key: String): String = getValue(key).jsonPrimitive.content

    private suspend fun door(
        selector: String,
        stream: Boolean = false,
        session: String = "provider-login-edits",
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

    private suspend fun <T> running(accounts: ConsoleAccounts? = null, checks: suspend () -> T): T {
        val daemon = Daemon(
            topology = TopologyLoader.parse(toml()),
            statePaths = statePaths,
            log = { logged.add(it) },
            refreshCall = { _, _ -> RefreshAttempt.Denied("test-denied") },
            startup = DaemonStartup(accounts = accounts, traceStores = gatewayTraceStores(statePaths)),
        )
        daemon.start()
        runCatching { awaitListening(controlPort) }
            .getOrElse { throw AssertionError("${it.message}; daemon log:\n${logged.joinToString("")}", it) }
        try {
            return checks()
        } finally {
            gamma.midway?.countDown()
            daemon.stop()
        }
    }

    /** The console's sign-in, with the provider's own browser flow scripted: the person signs the first login in
     *  again, or adds a labeled login, and the credential that lands on disk is a new one. */
    private fun scriptedSignIn(): ConsoleAccounts {
        val topology = TopologyLoader.parse(toml())
        val flow = LoginFlow { attempt, _ ->
            val label = attempt.label
            if (label == null) {
                Files.writeString(primaryFile, chatgpt(PRIMARY_TOKEN_AGAIN, "acct-primary"))
                SignInResult.SignedIn()
            } else {
                Files.createDirectories(poolDir)
                val token = if (label == "fresh") FRESH_TOKEN else "$label-token"
                Files.writeString(poolDir.resolve("$label.json"), chatgpt(token, "acct-$label", label = label))
                SignInResult.SignedIn(label)
            }
        }
        return ConsoleAccountsImpl(LoginSessions(flow = flow), topologies = ConsoleAccountsTopology { topology })
    }

    /** A ChatGPT provider and no head, with two more logins filed beside its first. */
    private fun toml(): String {
        if (!Files.exists(primaryFile)) Files.writeString(primaryFile, chatgpt(PRIMARY_TOKEN, "acct-primary"))
        Files.createDirectories(poolDir)
        Files.writeString(poolDir.resolve("work.json"), chatgpt(WORK_TOKEN, "acct-work", label = "work"))
        Files.writeString(poolDir.resolve("spare.json"), chatgpt(SPARE_TOKEN, "acct-spare", label = "spare"))
        val file = primaryFile.toString().replace("\\", "/")
        return """
            [daemon]
            control_port = $controlPort
            [providers.gamma]
            dialect = "openai-responses"
            base_url = "${gamma.baseUrl}"
            auth = { kind = "chatgpt-oauth", file = "$file" }
            [[providers.gamma.models]]
            id = "gamma-1"
            context_window = 200000
        """.trimIndent() + "\n" + neighbor
    }

    /** A ChatGPT sign-in; a [label]led one is filed in the pool, marked as the login it is (OAuthAccountFiles). */
    private fun chatgpt(token: String, account: String, label: String? = null): String {
        val filed = label?.let { """"splice_auth_kind":"chatgpt-oauth","splice_account_label":"$it",""" }.orEmpty()
        return """{$filed"tokens":{"access_token":"$token","refresh_token":"r","account_id":"$account"}}"""
    }
}

private const val SELECTOR = "claude-gamma--gamma-1"
private const val PRIMARY_TOKEN = "gamma-primary-token"
private const val PRIMARY_TOKEN_AGAIN = "gamma-primary-again-token"
private const val WORK_TOKEN = "gamma-work-token"
private const val SPARE_TOKEN = "gamma-spare-token"
private const val FRESH_TOKEN = "gamma-fresh-token"
private const val WAIT_MS = 20_000L
private val POLL = 50.milliseconds
