// End-to-end HTTP tests for Desktop mid-turn signed steering (`/api/desktop/steer` + `/hooks/steer/next` + mod lay):
// - Ed25519 `splice-cowork/v1` signature verification, one-time ID idempotency and conflict rejection.
// - Held long-poll `/hooks/steer/next` wakes immediately when a signed message arrives, supersedes older waiters on
//   mod reload, and delivers each verified message at most once across mod reload and daemon restart.
// - `DesktopSteerMod` lays the mod files and enables `splice-steer@local-desktop-app-uploads` while preserving
//   existing plugins and skipping rewrites when unchanged.
package splice.app.desktop

import io.ktor.client.request.get
import io.ktor.client.request.header
import io.ktor.client.request.post
import io.ktor.client.request.setBody
import io.ktor.client.statement.bodyAsText
import io.ktor.http.ContentType
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpStatusCode
import io.ktor.http.contentType
import io.ktor.server.application.ApplicationCall
import io.ktor.server.response.respondText
import io.ktor.server.routing.routing
import io.ktor.server.testing.testApplication
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.yield
import kotlinx.serialization.builtins.ListSerializer
import kotlinx.serialization.builtins.serializer
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.boolean
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import splice.app.control.ClaudeLink
import splice.app.control.ControlAuth
import splice.app.control.DaemonWrap
import splice.app.control.DesktopRoutes
import splice.app.control.FixturePorts
import splice.app.models.PoolCatalogRosters
import splice.app.provider.ModelRosters
import splice.app.provider.ServedProvider
import splice.app.provider.ServingProviders
import splice.auth.EndpointModels
import splice.client.desktop.DesktopAppConfig
import splice.core.config.UserHome
import splice.core.model.ModelCatalog
import splice.core.model.ModelEntry
import splice.core.topology.Topology
import splice.core.usage.QuotaFull
import splice.core.util.EnvReader
import splice.core.util.LogSink
import splice.desktop.ProviderLogin
import splice.desktop.setup.DesktopAppLibrary
import splice.desktop.steer.DesktopSteer
import splice.desktop.steer.DesktopSteerMod
import splice.desktop.steer.SignedSteerPaths
import splice.desktop.steer.SignedSteerVerifier
import splice.head.GatewayTurn
import splice.storage.config.MgmtKey
import splice.storage.config.StatePaths
import splice.storage.config.TurnKey
import splice.usage.quota.HeadUsageSource
import splice.usage.quota.UsageView
import java.nio.file.Files
import java.nio.file.Path
import java.security.KeyPair
import java.security.KeyPairGenerator
import java.security.Signature
import java.util.Base64

internal class DesktopSteerHttpTest {
    @TempDir
    lateinit var tempDir: Path

    private val listSerializer = ListSerializer(String.serializer())

    @Test
    fun `signed steer wakes held long-poll immediately and enforces once-only delivery across reload and restart`() =
        UserHome.within(tempDir.resolve("home-1")) {
            testApplication {
                val keys = generateEd25519()
                val stateDir = tempDir.resolve("state-1")
                val rig = steerRig(stateDir, keys)
                routing { rig.routes.register(this) }

                val target = "cli-session-alpha"
                val id1 = "steer-001"
                val text1 = "Stop refactoring and ship the fix."
                val sig1 = sign(keys, target, id1, text1)

                // Invalid signature is rejected with 403.
                val bad = client.post("/api/desktop/steer") {
                    header(HttpHeaders.Authorization, "Bearer ${rig.mgmtToken}")
                    contentType(ContentType.Application.Json)
                    setBody(steerPayload(target, id1, text1, sign(keys, target, id1, "tampered")))
                }
                assertEquals(HttpStatusCode.Forbidden, bad.status)

                // Start a held long-poll from the mod for `target`.
                coroutineScope {
                    val heldPoll = async {
                        client.get("/hooks/steer/next?session=$target&timeout_ms=5000") {
                            header(HttpHeaders.Authorization, "Bearer ${rig.turnToken}")
                        }
                    }
                    while (!rig.steer.isListening(target)) yield()

                    // Submitting a valid signed message wakes the held long-poll immediately (`active: true`).
                    val sent = client.post("/api/desktop/steer") {
                        header(HttpHeaders.Authorization, "Bearer ${rig.mgmtToken}")
                        contentType(ContentType.Application.Json)
                        setBody(steerPayload(target, id1, text1, sig1))
                    }
                    assertEquals(HttpStatusCode.OK, sent.status, sent.bodyAsText())
                    val sentJson = Json.parseToJsonElement(sent.bodyAsText()).jsonObject
                    assertEquals("queued", sentJson["status"]?.jsonPrimitive?.content)
                    assertTrue(sentJson["active"]?.jsonPrimitive?.boolean == true)

                    val pollResp = heldPoll.await()
                    assertEquals(HttpStatusCode.OK, pollResp.status, pollResp.bodyAsText())
                    val pollJson = Json.parseToJsonElement(pollResp.bodyAsText()).jsonObject
                    assertEquals(id1, pollJson["id"]?.jsonPrimitive?.content)
                    assertEquals(text1, pollJson["text"]?.jsonPrimitive?.content)
                }

                // Re-submitting the same ID + payload returns duplicate (`delivered: true`), never re-delivered.
                val dup = client.post("/api/desktop/steer") {
                    header(HttpHeaders.Authorization, "Bearer ${rig.mgmtToken}")
                    contentType(ContentType.Application.Json)
                    setBody(steerPayload(target, id1, text1, sig1))
                }
                assertEquals(HttpStatusCode.OK, dup.status)
                val dupJson = Json.parseToJsonElement(dup.bodyAsText()).jsonObject
                assertEquals("duplicate", dupJson["status"]?.jsonPrimitive?.content)
                assertTrue(dupJson["delivered"]?.jsonPrimitive?.boolean == true)

                // Same ID + different text is rejected with 409 Conflict.
                val conflict = client.post("/api/desktop/steer") {
                    header(HttpHeaders.Authorization, "Bearer ${rig.mgmtToken}")
                    contentType(ContentType.Application.Json)
                    setBody(steerPayload(target, id1, "different", sign(keys, target, id1, "different")))
                }
                assertEquals(HttpStatusCode.Conflict, conflict.status)
            }
        }

    @Test
    fun `signed steer supersedes stale waiter on reload and persists across restart`() =
        UserHome.within(tempDir.resolve("home-reload")) {
            testApplication {
                val keys = generateEd25519()
                val stateDir = tempDir.resolve("state-reload")
                val rig = steerRig(stateDir, keys)
                routing { rig.routes.register(this) }

                val target = "cli-session-reload"

                // A second waiter supersedes an older waiter (mod reload) without losing messages.
                coroutineScope {
                    val stalePoll = async {
                        client.get("/hooks/steer/next?session=$target&timeout_ms=5000") {
                            header(HttpHeaders.Authorization, "Bearer ${rig.turnToken}")
                        }
                    }
                    while (!rig.steer.isListening(target)) yield()
                    val freshPoll = async {
                        client.get("/hooks/steer/next?session=$target&timeout_ms=200") {
                            header(HttpHeaders.Authorization, "Bearer ${rig.turnToken}")
                        }
                    }
                    assertEquals(HttpStatusCode.NoContent, stalePoll.await().status)
                    assertEquals(HttpStatusCode.NoContent, freshPoll.await().status)
                }

                // Queue a message while no mod is connected (`active: false`), then simulate Splice restart.
                val id2 = "steer-002"
                val text2 = "Run the build next."
                val queuedOffline = client.post("/api/desktop/steer") {
                    header(HttpHeaders.Authorization, "Bearer ${rig.mgmtToken}")
                    contentType(ContentType.Application.Json)
                    setBody(steerPayload(target, id2, text2, sign(keys, target, id2, text2)))
                }
                assertEquals(HttpStatusCode.OK, queuedOffline.status)
                val queuedOfflineJson = Json.parseToJsonElement(queuedOffline.bodyAsText()).jsonObject
                assertFalse(queuedOfflineJson["active"]!!.jsonPrimitive.boolean)

                // Reloading DesktopSteer from disk preserves pending id2 and delivers it once.
                val reloadedPaths = SignedSteerPaths(stateDir, tempDir.resolve("xdg-none"))
                val reloaded = DesktopSteer(
                    StatePaths(baseOverride = stateDir).desktopSteerFile,
                    SignedSteerVerifier(reloadedPaths.keyPaths()),
                    reloadedPaths,
                )
                assertEquals(null, reloaded.takeNext("other-session", timeoutMs = 60L))
                val afterRestart = reloaded.takeNext(target, timeoutMs = 200L)
                assertEquals(id2, afterRestart?.id)
                assertEquals(text2, afterRestart?.text)
                assertEquals(null, reloaded.takeNext(target, timeoutMs = 60L))
            }
        }

    @Test
    fun `DesktopSteerMod lays plugin files and enables splice-steer without clobbering existing plugins`() =
        UserHome.within(tempDir.resolve("home-mod")) {
            testApplication {
                val stateDir = tempDir.resolve("state-mod")
                val xdg = tempDir.resolve("xdg-mod")
                val orgDir = xdg.resolve("claude-splice/Claude-3p/local-agent-mode-sessions/acct1/org1")
                Files.createDirectories(orgDir.resolve("cowork_plugins"))
                Files.writeString(
                    orgDir.resolve("cowork_plugins/installed_plugins.json"),
                    """{"version":2,"plugins":{"other@local":""" +
                        """[{"scope":"user","installPath":"/tmp/other","version":"1.0.0"}]}}""",
                )
                Files.writeString(
                    orgDir.resolve("cowork_settings.json"),
                    """{"enabledPlugins":{"other@local":true}}""",
                )

                val rig = steerRig(stateDir, generateEd25519(), xdgConfigHome = xdg, controlPort = 3096)
                routing { rig.routes.register(this) }
                val stateResp = client.get("/api/desktop") {
                    header(HttpHeaders.Authorization, "Bearer ${rig.mgmtToken}")
                }
                assertEquals(HttpStatusCode.OK, stateResp.status)

                val registerTs = orgDir.resolve(
                    "cowork_plugins/uploads/local-desktop-app-uploads/splice-steer/hooks/register.ts",
                )
                assertTrue(Files.isRegularFile(registerTs))
                val script = Files.readString(registerTs)
                assertTrue(script.contains("http://127.0.0.1:3096/hooks/steer"))
                assertTrue(script.contains("asUser: true, wait: false"))

                val installed = Json.parseToJsonElement(
                    Files.readString(orgDir.resolve("cowork_plugins/installed_plugins.json")),
                ).jsonObject["plugins"]!!.jsonObject
                assertTrue("other@local" in installed)
                assertTrue("splice-steer@local-desktop-app-uploads" in installed)

                val enabled = Json.parseToJsonElement(
                    Files.readString(orgDir.resolve("cowork_settings.json")),
                ).jsonObject["enabledPlugins"]!!.jsonObject
                assertTrue(enabled["other@local"]!!.jsonPrimitive.boolean)
                assertTrue(enabled["splice-steer@local-desktop-app-uploads"]!!.jsonPrimitive.boolean)

                // Second lay with same port leaves register.ts mtime untouched (avoids unnecessary mod reload).
                val beforeMtime = Files.getLastModifiedTime(registerTs)
                DesktopSteerMod(StatePaths(baseOverride = stateDir), SignedSteerPaths(stateDir, xdg)).lay(3096)
                assertEquals(beforeMtime, Files.getLastModifiedTime(registerTs))
            }
        }

    private data class SteerRig(
        val routes: DesktopRoutes,
        val steer: DesktopSteer,
        val mgmtToken: String,
        val turnToken: String,
    )

    private suspend fun steerRig(
        stateDir: Path,
        keys: KeyPair,
        xdgConfigHome: Path? = null,
        controlPort: Int = 0,
    ): SteerRig {
        Files.createDirectories(stateDir)
        val pubPem = "-----BEGIN PUBLIC KEY-----\n" +
            Base64.getEncoder().encodeToString(keys.public.encoded) +
            "\n-----END PUBLIC KEY-----\n"
        Files.writeString(stateDir.resolve("torad-code.pub"), pubPem)

        val env = EnvReader { name -> if (name == "XDG_CONFIG_HOME") xdgConfigHome?.toString() else null }
        val statePaths = StatePaths(baseOverride = stateDir, envReader = env)
        Files.writeString(statePaths.desktopFile, """{"on":true}""")
        val log = LogSink {}
        val mgmtKey = MgmtKey(statePaths)
        val turnKey = TurnKey(mgmtKey)
        val provider = object : ServedProvider {
            override val key: String = "codex"
            override val catalog: ModelCatalog = ModelCatalog(
                discoveryPrefix = "claude-codex--",
                pinnedModel = "gpt-6.2-sol",
                models = listOf(ModelEntry("gpt-6.2-sol", "GPT-6.2 Sol", contextWindow = 272_000)),
                defaultContextWindow = 272_000,
            )
            override val tiers: Map<String, String> = emptyMap()
            override val pinnedModel: String = "gpt-6.2-sol"
            override val dialect: String? = null
            override val usage: HeadUsageSource = HeadUsageSource { UsageView(0, 0, null) }
            override val usesLogin: Boolean = true
            override val forwardsClientAuth: Boolean = false
            override val maxRequestBytes: Int = 1_000_000
            override val requestReadTimeoutMs: Long = 5_000L
            override fun quotaFull(): QuotaFull? = null
            override suspend fun login(): ProviderLogin = ProviderLogin.Ready
            override suspend fun serve(call: ApplicationCall, turn: GatewayTurn) {
                call.respondText("""{"id":"msg_1","type":"message","content":[]}""", ContentType.Application.Json)
            }
            override suspend fun countTokens(call: ApplicationCall, turn: GatewayTurn) {
                call.respondText("""{"input_tokens":10}""", ContentType.Application.Json)
            }
        }
        val appDir = DesktopAppConfig(statePaths.envReader)
        val daemon = DaemonDesktop(
            Topology(),
            statePaths,
            log = log,
            library = DesktopAppLibrary(appDir, managedPaths = emptyList()),
            turnKey = turnKey,
        )
        val rosters = ModelRosters(statePaths, log, EndpointModels(statePaths.envReader))
        daemon.open(
            providers = ServingProviders { listOf(provider) },
            desktopOnly = ServingProviders { emptyList() },
            controlPort = controlPort,
            rosters = rosters,
            poolRosters = PoolCatalogRosters(emptyMap()) { null },
        )
        val ports = FixturePorts().also { it.desktop = daemon }
        val guard = ControlAuth(mgmtKey, log = {}).guard()
        val routes = DesktopRoutes(ports, guard, ClaudeLink(DaemonWrap { null }))
        return SteerRig(routes, requireNotNull(daemon.opened?.steer), mgmtKey.get(), turnKey.get())
    }

    private fun generateEd25519(): KeyPair = KeyPairGenerator.getInstance("Ed25519").generateKeyPair()

    private fun sign(keys: KeyPair, target: String, id: String, text: String): String {
        val payload = Json.encodeToString(listSerializer, listOf("splice-cowork/v1", target, id, text))
            .toByteArray(Charsets.UTF_8)
        val signer = Signature.getInstance("Ed25519")
        signer.initSign(keys.private)
        signer.update(payload)
        return Base64.getEncoder().encodeToString(signer.sign())
    }

    private fun steerPayload(target: String, id: String, text: String, signature: String): String =
        buildJsonObject {
            put("target", target)
            put("id", id)
            put("text", text)
            put("signature", signature)
        }.toString()
}
