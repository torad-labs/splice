// the real late native owner must become a selectable, ordered, read-only pool on its head.
package splice.app.auth.claude

import io.ktor.client.HttpClient
import io.ktor.client.engine.java.Java
import io.ktor.client.engine.mock.MockEngine
import io.ktor.client.engine.mock.respond
import io.ktor.client.request.bearerAuth
import io.ktor.client.request.get
import io.ktor.client.request.header
import io.ktor.client.request.post
import io.ktor.client.request.setBody
import io.ktor.client.statement.HttpResponse
import io.ktor.client.statement.bodyAsText
import io.ktor.http.ContentType
import io.ktor.http.HttpStatusCode
import io.ktor.http.contentType
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.async
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.yield
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.junit.jupiter.api.Assertions.assertArrayEquals
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertInstanceOf
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import splice.accounts.pool.HeadAccountPinSource
import splice.core.auth.ClientAuthProvider
import splice.core.auth.CredentialKey
import splice.core.client.LAUNCH_PROOF_HEADER
import splice.core.usage.ModelQuota
import splice.core.usage.PlanLimit
import splice.core.usage.QuotaSnapshot
import splice.core.usage.QuotaWindow
import splice.core.util.EnvReader
import splice.diagnostics.doctor.AccountPoolsRead
import splice.diagnostics.doctor.accounts.JdkAccountPoolRead
import splice.diagnostics.playground.PlaygroundHead
import splice.diagnostics.probe.UpstreamPlaygroundProbe
import splice.head.usage.CredentialQuotaFiles
import splice.upstream.RetryNotice
import splice.usage.quota.QuotaProbes
import java.nio.file.Files
import java.nio.file.Path

internal const val NATIVE_HEAD = "claude"
internal const val NATIVE_SELECTOR = "native:claude"
internal const val NATIVE_ACCESS_EXPIRY = 4_102_444_800_000L

class ClaudeNativePoolWiringTest {
    @TempDir
    lateinit var home: Path

    private val fixture by lazy { ClaudeNativePoolFixture(home) }
    private val paths get() = fixture.paths

    // GOOD TEST: it caught a real mistake (Nov 28 to Dec 28, 2026).
    @Test
    fun `the native place becomes an active pool and is the one sent`() = runBlocking {
        fixture.seed("native")
        val rig = fixture.rig()
        try {
            assertTrue(
                requireNotNull(rig.head.authSurface.accountPool).active,
                "the native owner must publish its place",
            )
            var authorization: String? = null
            HttpClient(
                MockEngine {
                    authorization = it.headers["Authorization"]
                    respond("{}", HttpStatusCode.OK)
                },
            ).use { client ->
                splice.diagnostics.probe.UpstreamPlaygroundProbe(rig.plane.playgroundProviders, client)
                    .run(PlaygroundHead(NATIVE_HEAD, rig.head.auth), "synthetic native selection", null)
            }
            assertEquals("Bearer synthetic-native", authorization)
        } finally {
            rig.close()
        }
    }

    // GOOD TEST: it caught a real mistake (Nov 28 to Dec 28, 2026).
    @Test
    fun `a weekly limit preserves the credential and the true reset`() = runBlocking {
        fixture.seed("native")
        val files = listOf(home.resolve(".claude/.credentials.json"))
        val before = files.map(Files::readAllBytes)
        val sent = java.util.concurrent.CopyOnWriteArrayList<String?>()
        val bodies = java.util.concurrent.CopyOnWriteArrayList<String>()
        val upstream = fixture.nativeUpstream(sent, bodies).start()
        val port = upstream.engine.resolvedConnectors().single().port
        val rig = fixture.rig(upstreamUrl = "http://127.0.0.1:$port")
        try {
            HttpClient(Java).use { client ->
                assertWeeklyRefusal(client, rig)
                assertWeeklyRefusal(client, rig)
                assertEquals(listOf("Bearer synthetic-native", "Bearer synthetic-native"), sent)
            }
            files.forEachIndexed { index, file -> assertArrayEquals(before[index], Files.readAllBytes(file)) }
        } finally {
            rig.close()
            upstream.stop()
        }
    }

    /** Family L retains the real weekly reset: the one login has no standby to recheck. */
    private suspend fun assertWeeklyRefusal(client: HttpClient, rig: ClaudeNativePoolFixture.Rig) {
        val before = System.currentTimeMillis() / 1_000L
        val turn = nativeTurn(client, rig)
        val after = System.currentTimeMillis() / 1_000L
        assertEquals(HttpStatusCode.TooManyRequests, turn.status)
        val error = Json.parseToJsonElement(turn.bodyAsText()).jsonObject.getValue("error").jsonObject
        assertEquals("rate_limit_error", error.getValue("type").jsonPrimitive.content)
        val message = error.getValue("message").jsonPrimitive.content
        assertTrue(message.startsWith("[splice] "), message)
        val reset = checkNotNull(turn.headers["anthropic-ratelimit-unified-7d-reset"]).toLong()
        val wait = checkNotNull(turn.headers["retry-after"]).toLong()
        // nativeUpstream names a reset one hour after it answers.
        assertTrue(reset in before + 3_600L..after + 3_600L, "the per-window member retains the true reset: $reset")
        assertTrue(
            wait in reset - after..reset - before,
            "no other login can serve a recheck, so the client waits for the true reset: $wait",
        )
    }

    // GOOD TEST: it caught a real mistake (Nov 28 to Dec 28, 2026).
    @Test
    fun `status counts the login out of a model its provider just refused there while its reading has room`() =
        runBlocking {
            // Nov 12, 2026: Anthropic refused Fable on the login in use, whose reading said 99%, and `splice status`
            // went on counting Fable used up on six logins of eight where seven could no longer serve it. The rig's
            // one model stands in for Fable: its week reads 99% as the provider names it, "Synthetic".
            val reset = System.currentTimeMillis() / 1_000L + 86_400L
            fixture.seed(
                "native",
                NATIVE_ACCESS_EXPIRY,
                QuotaSnapshot(
                    sevenDay = QuotaWindow(55.0, reset, 604_800L),
                    models = listOf(ModelQuota("Synthetic", 99.0, reset)),
                    updatedAt = System.currentTimeMillis(),
                ),
            )
            val sent = java.util.concurrent.CopyOnWriteArrayList<String?>()
            val bodies = java.util.concurrent.CopyOnWriteArrayList<String>()
            val upstream = fixture.nativeUpstream(sent, bodies, claim = "seven_day_overage_included").start()
            val port = upstream.engine.resolvedConnectors().single().port
            val rig = fixture.rig(upstreamUrl = "http://127.0.0.1:$port")
            try {
                HttpClient(Java).use { client ->
                    assertEquals(HttpStatusCode.TooManyRequests, nativeTurn(client, rig).status)
                }
                // `splice status` in another shell: the daemon's /api/accounts, read with the management key.
                val state = Files.createDirectories(home.resolve("status-shell"))
                Files.writeString(state.resolve("mgmt-key"), rig.key.get())
                val env = mapOf("SPLICE_STATE_DIR" to state.toString())
                val read = JdkAccountPoolRead()(rig.server.listeningPort, EnvReader { env[it] })
                val pools = assertInstanceOf(AccountPoolsRead.Read::class.java, read)
                val said = requireNotNull(pools.summary(NATIVE_HEAD))
                assertTrue(said.contains("Synthetic used up on every login"), said)
            } finally {
                rig.close()
                upstream.stop()
            }
        }

    private suspend fun nativeTurn(client: HttpClient, rig: ClaudeNativePoolFixture.Rig): HttpResponse =
        client.post("http://127.0.0.1:${rig.head.head.port}/v1/messages") {
            bearerAuth("synthetic-caller")
            header(LAUNCH_PROOF_HEADER, rig.proof)
            contentType(ContentType.Application.Json)
            setBody(
                """{"model":"synthetic-model","stream":false,"max_tokens":32,""" +
                    """"messages":[{"role":"user","content":"synthetic native turn"}]}""",
            )
        }

    // GOOD TEST: it caught a real mistake (Nov 28 to Dec 28, 2026).
    @Test
    fun `native expiry is read on the next selection without waiting for the cached evidence TTL`() = runBlocking {
        fixture.seed("native")
        val rig = fixture.rig()
        try {
            assertEquals(NATIVE_SELECTOR, rig.plane.playgroundProviders.target(NATIVE_HEAD)?.login?.label)
            fixture.seed("native", expiresAt = 1L)
            val expired = rig.head.authSurface.accountPool?.view(null)?.accounts?.single { it.label == NATIVE_SELECTOR }
            assertEquals(false, expired?.available)
        } finally {
            rig.close()
        }
    }

    // GOOD TEST: it caught a real mistake (Nov 28 to Dec 28, 2026).
    @Test
    fun `removing the native credential restores forwarding and readding one restores selection`() = runBlocking {
        fixture.seed("native")
        val rig = fixture.rig()
        try {
            Files.delete(home.resolve(".claude/.credentials.json"))
            assertEquals(false, rig.head.authSurface.accountPool?.active)
            assertNull(rig.plane.playgroundProviders.target(NATIVE_HEAD)?.login)
            fixture.seed("native")
            assertEquals(true, rig.head.authSurface.accountPool?.active)
            assertEquals(NATIVE_SELECTOR, rig.plane.playgroundProviders.target(NATIVE_HEAD)?.login?.label)
        } finally {
            rig.close()
        }
    }

    // GOOD TEST: it caught a real mistake (Nov 28 to Dec 28, 2026).
    @Test
    fun `a captured native refusal cannot hold a replacement credential at the same physical place`() = runBlocking {
        fixture.seed("native")
        val rig = fixture.rig()
        val entered = CompletableDeferred<Unit>()
        val released = CompletableDeferred<Unit>()
        fixture.delayedClient(entered, released).use { client ->
            try {
                val probe = UpstreamPlaygroundProbe(rig.plane.playgroundProviders, client)
                val first = async { probe.run(PlaygroundHead(NATIVE_HEAD, rig.head.auth), "synthetic", null) }
                withTimeout(10_000L) { entered.await() }
                val previous = requireNotNull(rig.plane.playgroundProviders.target(NATIVE_HEAD)?.login?.selectedAccount)
                previous.cooldown.planHold.hold(
                    PlanLimit("seven_day", System.currentTimeMillis() / 1_000L + 3_600L),
                    RetryNotice {},
                )
                val file = fixture.replaceNative()
                val before = Files.readAllBytes(file)
                val pin = requireNotNull(rig.head.authSurface.accountPool as? HeadAccountPinSource)
                assertTrue(pin.pin(NATIVE_SELECTOR))
                probe.run(PlaygroundHead(NATIVE_HEAD, rig.head.auth), "synthetic", null)
                released.complete(Unit)
                first.await()
                val replacement = rig.head.authSurface.accountPool.view(null).accounts
                    .single { it.label == NATIVE_SELECTOR }
                assertTrue(replacement.available)
                assertArrayEquals(before, Files.readAllBytes(file))
            } finally {
                released.complete(Unit)
                rig.close()
            }
        }
    }

    // GOOD TEST: it caught a real mistake (Nov 28 to Dec 28, 2026).
    @Test
    fun `native pollers use live access tokens and never change credentials`() = runBlocking {
        fixture.seed("native")
        val nativeFile = home.resolve(".claude/.credentials.json")
        val nativeBefore = Files.readAllBytes(nativeFile)
        val polled = CompletableDeferred<Unit>()
        val requests = java.util.concurrent.CopyOnWriteArrayList<String?>()
        HttpClient(
            MockEngine {
                requests.add(it.headers["Authorization"])
                assertEquals("synthetic-client", it.headers["User-Agent"])
                polled.complete(Unit)
                respond("""{"five_hour":{"utilization":37.0,"resets_at":"2039-12-31T00:00:00Z"}}""", HttpStatusCode.OK)
            },
        ).use { client ->
            val rig = fixture.rig(QuotaProbes(client))
            try {
                withTimeout(10_000L) {
                    polled.await()
                    while (
                        rig.head.authSurface.accountPool?.view(null)?.accounts?.single { it.label == NATIVE_SELECTOR }
                            ?.quota?.fiveHour?.usedPercent != 37.0
                    ) {
                        yield()
                    }
                }
                assertEquals(listOf("Bearer synthetic-native"), requests)
                assertArrayEquals(nativeBefore, Files.readAllBytes(nativeFile))
                val key = requireNotNull(
                    CredentialKey.fromHeaders(mapOf("Authorization" to "Bearer synthetic-native")),
                )
                val snapshot = CredentialQuotaFiles(paths.quotaFile(NATIVE_HEAD), {}).read(key)
                assertEquals(37.0, snapshot?.fiveHour?.usedPercent)
                rig.plane.providerAssembly.claudePoolChanges.publish(NATIVE_HEAD)
                val republished = rig.head.authSurface.accountPool?.view(null)?.accounts
                    ?.single { it.label == NATIVE_SELECTOR }
                assertEquals(37.0, republished?.quota?.fiveHour?.usedPercent)
            } finally {
                rig.close()
            }
        }
    }

    private fun seedUsage(place: String, percent: Double, observed: Long, expiresAt: Long) {
        fixture.seed(
            place,
            expiresAt,
            splice.core.usage.QuotaSnapshot(
                sevenDay = splice.core.usage.QuotaWindow(
                    percent,
                    System.currentTimeMillis() / 1_000L + 86_400L,
                    604_800L,
                ),
                updatedAt = observed,
            ),
        )
    }

    // GOOD TEST: it caught a real mistake (Nov 28 to Dec 28, 2026).
    @Test
    fun `usage reads the login that carried the request`() = runBlocking {
        val observed = System.currentTimeMillis()
        seedUsage("native", 98.0, observed, NATIVE_ACCESS_EXPIRY)
        val sent = java.util.concurrent.CopyOnWriteArrayList<String?>()
        val bodies = java.util.concurrent.CopyOnWriteArrayList<String>()
        val upstream = fixture.nativeUpstream(sent, bodies, refusedCredential = null).start()
        val port = upstream.engine.resolvedConnectors().single().port
        val rig = fixture.rig(upstreamUrl = "http://127.0.0.1:$port")
        try {
            HttpClient(Java).use { client ->
                assertEquals(HttpStatusCode.OK, nativeTurn(client, rig).status)
                assertEquals(listOf("Bearer synthetic-native"), sent)
                val accounts = client.get("http://127.0.0.1:${rig.server.listeningPort}/api/accounts") {
                    bearerAuth(rig.key.get())
                }
                val native = Json.parseToJsonElement(accounts.bodyAsText()).jsonObject
                    .getValue("accounts").jsonArray.single {
                        it.jsonObject["selector_key"]?.jsonPrimitive?.content == NATIVE_SELECTOR
                    }
                assertEquals("true", native.jsonObject.getValue("carrying_request").jsonPrimitive.content)
                val response = client.get("http://127.0.0.1:${rig.server.listeningPort}/api/usage") {
                    bearerAuth(rig.key.get())
                }
                assertEquals(HttpStatusCode.OK, response.status)
                val head = Json.parseToJsonElement(response.bodyAsText()).jsonObject
                    .getValue("heads").jsonArray.single().jsonObject
                assertEquals("null", head.getValue("account_pool").jsonObject.getValue("selected_label").toString())
                val usage = head.getValue("usage").jsonObject
                val weekly = usage.getValue("quota").jsonObject.getValue("seven_day").jsonObject
                assertEquals("98", weekly.getValue("used_pct").jsonPrimitive.content)
                assertEquals((observed / 1_000L).toString(), weekly.getValue("observed_at").jsonPrimitive.content)
                val warn = usage.getValue("warn").jsonObject
                assertEquals("98", warn.getValue("pct").jsonPrimitive.content)
                assertTrue(warn.getValue("level").jsonPrimitive.content != "ok")
            }
        } finally {
            rig.close()
            upstream.stop()
        }
    }

    // GOOD TEST: it caught a real mistake (Nov 28 to Dec 28, 2026).
    @Test
    fun `an expired native place is read as expired and its credential is never refreshed or written`() = runBlocking {
        fixture.seed("native", expiresAt = 1L)
        val file = home.resolve(".claude/.credentials.json")
        val before = Files.readAllBytes(file)
        val rig = fixture.rig()
        try {
            val native = rig.plane.providerAssembly.claudeAccounts(NATIVE_HEAD, ClientAuthProvider(NATIVE_HEAD))
                .single { it.label == NATIVE_SELECTOR }
            assertNull(native.auth.refresh(), "only the Claude Code owning a native place may refresh it")
            assertArrayEquals(before, Files.readAllBytes(file), "splice must never write native credentials")
            val pool = requireNotNull(rig.head.authSurface.accountPool).view(null)
            assertEquals(false, pool.accounts.single { it.label == NATIVE_SELECTOR }.available)
            assertTrue(native.auth.describe().fields["refusal"].orEmpty().contains("expired"))
            HttpClient(Java).use { client ->
                val response = client.get("http://127.0.0.1:${rig.server.listeningPort}/api/accounts") {
                    bearerAuth(rig.key.get())
                }
                val rows = Json.parseToJsonElement(response.bodyAsText()).jsonObject.getValue("accounts").jsonArray
                assertEquals(1, rows.size, "the native place must not also appear as a managed pool row")
                val expired = rows.single { it.jsonObject["label"]?.jsonPrimitive?.content == "claude" }.jsonObject
                assertEquals("false", expired.getValue("available").jsonPrimitive.content)
                assertEquals(
                    "Access token expired. Run claude once and Claude Code renews it.",
                    expired.getValue("refusal").jsonPrimitive.content,
                )
                assertEquals(NATIVE_SELECTOR, expired.getValue("selector_key").jsonPrimitive.content)
                assertEquals("claude", expired.getValue("edit_target").jsonObject.getValue("id").jsonPrimitive.content)
            }
        } finally {
            rig.close()
        }
    }
}
