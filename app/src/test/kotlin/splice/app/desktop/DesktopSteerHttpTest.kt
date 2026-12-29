// End-to-end HTTP tests for Desktop mid-turn signed steering:
// - Ed25519 `splice-cowork/v1` signature verification, one-time ID idempotency and conflict rejection.
// - Delivery states (`handed`, `entered`, `missed`, `not_active`, `unknown`) via `/api/desktop/steer`,
//   `/api/desktop/steer/{id}`, `/hooks/steer/next`, `/hooks/steer/receipt`, and `/hooks/steer/idle`.
// - No pending queue when nobody is listening (grace wait catches brief poll gaps; otherwise `not_active`).
// - No plaintext message text stored in `desktop-steer.json` (digests only).
// - `DesktopSteerMod` gates on `torad-code.pub`, respects explicit `false`, and leaves unreadable JSON untouched.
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
import io.ktor.server.routing.get
import io.ktor.server.routing.routing
import io.ktor.server.testing.testApplication
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.withTimeout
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
import splice.desktop.steer.DesktopDeliveryTiming
import splice.desktop.steer.DesktopPeerDirectDelivery
import splice.desktop.steer.DesktopSteer
import splice.desktop.steer.DesktopSteerMod
import splice.desktop.steer.DesktopThreadRelay
import splice.desktop.steer.SignedSteerPaths
import splice.head.GatewayTurn
import splice.sessions.peer.journal.PeerJournal
import splice.sessions.peer.store.DeliveryStatus
import splice.sessions.peer.store.PeerRegistration
import splice.sessions.peer.store.PeerRequest
import splice.sessions.peer.store.PeerStore
import splice.sessions.peercontrol.DesktopPeerReceipt
import splice.sessions.peercontrol.PeerParts
import splice.sessions.peercontrol.PeerSelfRoutes
import splice.sessions.peercontrol.PeerServiceSource
import splice.sessions.peercontrol.PeerServices
import splice.sessions.peerhost.PeerMailbox
import splice.sessions.registry.RouteOfPid
import splice.sessions.registry.SessionRegistry
import splice.sessions.registry.SessionRoute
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
import java.time.Instant
import java.util.Base64
import java.util.UUID
import java.util.concurrent.CopyOnWriteArrayList

internal class DesktopSteerHttpTest {
    @TempDir
    lateinit var tempDir: Path

    private val listSerializer = ListSerializer(String.serializer())

    @Test
    fun `signed steer hands to live mod, records entered receipt, and stores only digests on disk`() =
        UserHome.within(tempDir.resolve("home-1")) {
            testApplication {
                val keys = generateEd25519()
                val stateDir = tempDir.resolve("state-1")
                val rig = steerRig(stateDir, keys)
                routing { rig.routes.register(this) }

                val target = "cli-session-alpha"
                val id1 = "steer-001"
                val text1 = "SECRET-STEER-BODY-NEVER-PERSISTED"
                val sig1 = sign(keys, target, id1, text1)

                val bad = client.post("/api/desktop/steer") {
                    header(HttpHeaders.Authorization, "Bearer ${rig.mgmtToken}")
                    contentType(ContentType.Application.Json)
                    setBody(steerPayload(target, id1, text1, sign(keys, target, id1, "tampered")))
                }
                assertEquals(HttpStatusCode.Forbidden, bad.status)

                coroutineScope {
                    val heldPoll = async {
                        client.get("/hooks/steer/next?session=$target&timeout_ms=5000") {
                            header(HttpHeaders.Authorization, "Bearer ${rig.turnToken}")
                        }
                    }
                    rig.steer.awaitWaiting(target, heldPoll)

                    val sent = client.post("/api/desktop/steer") {
                        header(HttpHeaders.Authorization, "Bearer ${rig.mgmtToken}")
                        contentType(ContentType.Application.Json)
                        setBody(steerPayload(target, id1, text1, sig1))
                    }
                    assertEquals(HttpStatusCode.OK, sent.status, sent.bodyAsText())
                    val sentJson = Json.parseToJsonElement(sent.bodyAsText()).jsonObject
                    assertEquals("handed", sentJson["delivery"]?.jsonPrimitive?.content)

                    val pollResp = heldPoll.await()
                    assertEquals(HttpStatusCode.OK, pollResp.status, pollResp.bodyAsText())
                    val pollJson = Json.parseToJsonElement(pollResp.bodyAsText()).jsonObject
                    assertEquals(id1, pollJson["id"]?.jsonPrimitive?.content)
                    assertEquals(text1, pollJson["text"]?.jsonPrimitive?.content)
                    assertEquals(true, pollJson["asUser"]?.jsonPrimitive?.boolean)
                }

                // A late entered receipt settles an uncertain handoff; a duplicate unknown cannot undo it.
                for (status in listOf("unknown", "entered", "unknown")) {
                    val receipt = client.post("/hooks/steer/receipt") {
                        header(HttpHeaders.Authorization, "Bearer ${rig.turnToken}")
                        contentType(ContentType.Application.Json)
                        setBody("""{"id":"$id1","status":"$status"}""")
                    }
                    assertEquals(HttpStatusCode.OK, receipt.status)
                }
                val statusResp = client.get("/api/desktop/steer/$id1") {
                    header(HttpHeaders.Authorization, "Bearer ${rig.mgmtToken}")
                }
                assertEquals(HttpStatusCode.OK, statusResp.status)
                assertEquals(
                    "entered",
                    Json.parseToJsonElement(statusResp.bodyAsText()).jsonObject["delivery"]?.jsonPrimitive?.content,
                )

                // Persisted state file never stores plaintext message text.
                val onDisk = Files.readString(StatePaths(baseOverride = stateDir).desktopSteerFile)
                assertFalse(text1 in onDisk)
                assertTrue(id1 in onDisk)

                // Re-submitting same ID returns duplicate (`entered`); different text returns 409.
                val dup = client.post("/api/desktop/steer") {
                    header(HttpHeaders.Authorization, "Bearer ${rig.mgmtToken}")
                    contentType(ContentType.Application.Json)
                    setBody(steerPayload(target, id1, text1, sig1))
                }
                assertEquals(HttpStatusCode.OK, dup.status)
                assertEquals(
                    "entered",
                    Json.parseToJsonElement(dup.bodyAsText()).jsonObject["delivery"]?.jsonPrimitive?.content,
                )

                val conflict = client.post("/api/desktop/steer") {
                    header(HttpHeaders.Authorization, "Bearer ${rig.mgmtToken}")
                    contentType(ContentType.Application.Json)
                    setBody(steerPayload(target, id1, "different", sign(keys, target, id1, "different")))
                }
                assertEquals(HttpStatusCode.Conflict, conflict.status)
            }
        }

    @Test
    fun `a pinned key that cannot be read does not keep the other pinned key from being used`() =
        UserHome.within(tempDir.resolve("home-keys")) {
            testApplication {
                val keys = generateEd25519()
                val stateDir = tempDir.resolve("state-keys")
                val xdg = tempDir.resolve("xdg-keys")
                val rig = steerRig(stateDir, keys, xdgConfigHome = xdg)
                routing { rig.routes.register(this) }
                val pinned = stateDir.resolve("torad-code.pub")
                val other = Files.createDirectories(xdg.resolve("claude-splice/Claude-3p/splice-wake"))
                Files.copy(pinned, other.resolve("torad-code.pub"))
                Files.setPosixFilePermissions(pinned, emptySet())

                val sent = client.post("/api/desktop/steer") {
                    header(HttpHeaders.Authorization, "Bearer ${rig.mgmtToken}")
                    contentType(ContentType.Application.Json)
                    val text = "Signed with the readable key"
                    setBody(steerPayload("cli-keys", "steer-keys", text, sign(keys, "cli-keys", "steer-keys", text)))
                }
                assertEquals(HttpStatusCode.OK, sent.status, sent.bodyAsText())
            }
        }

    @Test
    fun `idle cancels waiter immediately and not_active leaves nothing pending for later polls`() =
        UserHome.within(tempDir.resolve("home-idle")) {
            testApplication {
                val keys = generateEd25519()
                val stateDir = tempDir.resolve("state-idle")
                val rig = steerRig(stateDir, keys)
                routing { rig.routes.register(this) }

                val target = "cli-session-idle"

                // Held waiter is immediately cancelled when mod posts /hooks/steer/idle on turn.complete.
                coroutineScope {
                    // An expired poll answers 204 too, so this one expires long after the wait below gives up.
                    val held = async {
                        client.get("/hooks/steer/next?session=$target&timeout_ms=30000") {
                            header(HttpHeaders.Authorization, "Bearer ${rig.turnToken}")
                        }
                    }
                    rig.steer.awaitWaiting(target, held)
                    val idleResp = client.post("/hooks/steer/idle?session=$target") {
                        header(HttpHeaders.Authorization, "Bearer ${rig.turnToken}")
                    }
                    assertEquals(HttpStatusCode.NoContent, idleResp.status)
                    assertEquals(HttpStatusCode.NoContent, withTimeout(10_000L) { held.await() }.status)
                }

                // Submitting while nobody listens returns `not_active` and keeps NO pending copy.
                val id2 = "steer-not-active"
                val text2 = "Fall back to window route."
                val sent = client.post("/api/desktop/steer") {
                    header(HttpHeaders.Authorization, "Bearer ${rig.mgmtToken}")
                    contentType(ContentType.Application.Json)
                    setBody(steerPayload(target, id2, text2, sign(keys, target, id2, text2)))
                }
                assertEquals(HttpStatusCode.OK, sent.status)
                assertEquals(
                    "not_active",
                    Json.parseToJsonElement(sent.bodyAsText()).jsonObject["delivery"]?.jsonPrimitive?.content,
                )

                // A later poll on the next turn must NOT pick up the `not_active` message.
                val laterPoll = client.get("/hooks/steer/next?session=$target&timeout_ms=100") {
                    header(HttpHeaders.Authorization, "Bearer ${rig.turnToken}")
                }
                assertEquals(HttpStatusCode.NoContent, laterPoll.status)

                // Because `not_active` is forgotten, the SAME ID can succeed once the chat starts working!
                coroutineScope {
                    val activePoll = async {
                        client.get("/hooks/steer/next?session=$target&timeout_ms=5000") {
                            header(HttpHeaders.Authorization, "Bearer ${rig.turnToken}")
                        }
                    }
                    rig.steer.awaitWaiting(target, activePoll)
                    val retry = client.post("/api/desktop/steer") {
                        header(HttpHeaders.Authorization, "Bearer ${rig.mgmtToken}")
                        contentType(ContentType.Application.Json)
                        setBody(steerPayload(target, id2, text2, sign(keys, target, id2, text2)))
                    }
                    assertEquals(HttpStatusCode.OK, retry.status)
                    assertEquals(
                        "handed",
                        Json.parseToJsonElement(retry.bodyAsText()).jsonObject["delivery"]?.jsonPrimitive?.content,
                    )
                    assertEquals(HttpStatusCode.OK, activePoll.await().status)
                }
            }
        }

    @Test
    fun `DesktopSteerMod gates on torad-code pub, respects explicit false, and leaves broken JSON untouched`() =
        UserHome.within(tempDir.resolve("home-mod")) {
            testApplication {
                val stateNoKey = tempDir.resolve("state-nokey")
                val xdgNoKey = tempDir.resolve("xdg-nokey")
                val orgNoKey = xdgNoKey.resolve("claude-splice/Claude-3p/local-agent-mode-sessions/acct1/org1")
                Files.createDirectories(orgNoKey.resolve("cowork_plugins"))
                val rigNoKey = steerRig(stateNoKey, keys = null, xdgConfigHome = xdgNoKey, controlPort = 3096)
                routing { rigNoKey.routes.register(this) }
                val noKeyResp = client.get("/api/desktop") {
                    header(HttpHeaders.Authorization, "Bearer ${rigNoKey.mgmtToken}")
                }
                assertEquals(HttpStatusCode.OK, noKeyResp.status)
                assertFalse(
                    Files.exists(
                        orgNoKey.resolve("cowork_plugins/uploads/local-desktop-app-uploads/splice-steer"),
                    ),
                )

                // With torad-code.pub present: respects explicit false and leaves broken JSON untouched.
                val stateDir = tempDir.resolve("state-mod")
                val xdg = tempDir.resolve("xdg-mod")
                val orgDisabled = xdg.resolve("claude-splice/Claude-3p/local-agent-mode-sessions/acct1/org-disabled")
                val orgBroken = xdg.resolve("claude-splice/Claude-3p/local-agent-mode-sessions/acct1/org-broken")
                Files.createDirectories(orgDisabled.resolve("cowork_plugins"))
                Files.createDirectories(orgBroken.resolve("cowork_plugins"))
                Files.writeString(
                    orgDisabled.resolve("cowork_settings.json"),
                    """{"enabledPlugins":{"splice-steer@local-desktop-app-uploads":false,"other@local":true}}""",
                )
                val brokenText = "{not valid json"
                Files.writeString(orgBroken.resolve("cowork_settings.json"), brokenText)
                Files.writeString(orgBroken.resolve("cowork_plugins/installed_plugins.json"), brokenText)

                steerRig(stateDir, keys = generateEd25519(), xdgConfigHome = xdg, controlPort = 3096)

                val disabledEnabled = Json.parseToJsonElement(
                    Files.readString(orgDisabled.resolve("cowork_settings.json")),
                ).jsonObject["enabledPlugins"]!!.jsonObject
                assertFalse(disabledEnabled["splice-steer@local-desktop-app-uploads"]!!.jsonPrimitive.boolean)
                assertTrue(disabledEnabled["other@local"]!!.jsonPrimitive.boolean)

                assertEquals(brokenText, Files.readString(orgBroken.resolve("cowork_settings.json")))
                assertEquals(brokenText, Files.readString(orgBroken.resolve("cowork_plugins/installed_plugins.json")))

                // Idempotent lay leaves register.ts mtime untouched.
                val registerTs = orgDisabled.resolve(
                    "cowork_plugins/uploads/local-desktop-app-uploads/splice-steer/hooks/register.ts",
                )
                assertTrue(Files.isRegularFile(registerTs))
                val beforeMtime = Files.getLastModifiedTime(registerTs)
                DesktopSteerMod(StatePaths(baseOverride = stateDir), SignedSteerPaths(stateDir, xdg)).lay(3096)
                assertEquals(beforeMtime, Files.getLastModifiedTime(registerTs))
            }
        }

    @Test
    fun `peer message to dp- chat delivers with asUser false, marks mail read on entered, and waits when idle`() =
        UserHome.within(tempDir.resolve("home-peer")) {
            testApplication {
                val fixture = desktopPeerFixture(tempDir.resolve("state-peer"), tempDir.resolve("xdg-peer"))
                val rig = steerRig(fixture.stateDir, generateEd25519(), xdgConfigHome = fixture.xdg)
                routing { rig.routes.register(this) }

                val receipts = CopyOnWriteArrayList<Pair<String, DeliveryStatus>>()
                val onReceipt: (String) -> DesktopPeerReceipt = { id ->
                    DesktopPeerReceipt { status, _ -> receipts += id to status }
                }
                val delivery = DesktopPeerDirectDelivery(
                    steer = { rig.steer },
                    mail = { fixture.mailbox },
                    log = LogSink {},
                )
                try {
                    val deliveredId = coroutineScope {
                        val heldPoll = async {
                            client.get("/hooks/steer/next?session=${fixture.cliId}&timeout_ms=5000") {
                                header(HttpHeaders.Authorization, "Bearer ${rig.turnToken}")
                            }
                        }
                        rig.steer.awaitWaiting(fixture.cliId, heldPoll)
                        val busyReceipt = onReceipt("msg-busy")
                        delivery.deliver(fixture.dpPeer, "msg-busy", "eli", "Please review PR #42", busyReceipt)

                        val pollResp = heldPoll.await()
                        assertEquals(HttpStatusCode.OK, pollResp.status, pollResp.bodyAsText())
                        val pollJson = Json.parseToJsonElement(pollResp.bodyAsText()).jsonObject
                        assertEquals(false, pollJson["asUser"]?.jsonPrimitive?.boolean)
                        assertEquals(
                            "Message from the session eli (mail msg-busy):\n\nPlease review PR #42",
                            pollJson["text"]?.jsonPrimitive?.content,
                        )
                        requireNotNull(pollJson["id"]?.jsonPrimitive?.content)
                    }
                    assertTrue(receipts.isEmpty(), "delivered receipt must wait until the mod confirms entered")

                    val receipt = client.post("/hooks/steer/receipt") {
                        header(HttpHeaders.Authorization, "Bearer ${rig.turnToken}")
                        contentType(ContentType.Application.Json)
                        setBody("""{"id":"$deliveredId","status":"entered"}""")
                    }
                    assertEquals(HttpStatusCode.OK, receipt.status)
                    withTimeout(5_000L) {
                        while (fixture.mailbox.readCursor(fixture.dpPeer) < 1L || receipts.size < 1) yield()
                    }
                    assertEquals(1L, fixture.mailbox.counts(fixture.dpPeer).unread)

                    delivery.deliver(fixture.dpPeer, "msg-idle", "eli", "Wake up", onReceipt("msg-idle"))
                    withTimeout(5_000L) { while (receipts.size < 2) yield() }
                    assertEquals(1L, PeerJournal(fixture.peerDir, LogSink {}).unread())
                    assertEquals(
                        listOf("msg-busy" to DeliveryStatus.DELIVERED, "msg-idle" to DeliveryStatus.HELD),
                        receipts.toList(),
                    )
                } finally {
                    delivery.close()
                }
            }
        }

    private data class DesktopPeerFixture(
        val stateDir: Path,
        val xdg: Path,
        val cliId: String,
        val dpPeer: String,
        val peerDir: Path,
        val mailbox: PeerMailbox,
        val chatFile: Path,
    )

    private fun desktopPeerFixture(stateDir: Path, xdg: Path): DesktopPeerFixture {
        val orgDir = xdg.resolve("claude-splice/Claude-3p/local-agent-mode-sessions/acct1/org1")
        Files.createDirectories(orgDir)
        val localId = "local_${UUID.randomUUID()}"
        val cliId = UUID.randomUUID().toString()
        val spaceId = "space-123"
        val chatFile = orgDir.resolve("$localId.json")
        Files.writeString(chatFile, """{"sessionId":"$localId","cliSessionId":"$cliId","spaceId":"$spaceId"}""")
        val dpSuffix = UUID.nameUUIDFromBytes("$chatFile:\"$spaceId\"".toByteArray())
            .toString().replace("-", "").take(28)
        val dpPeer = "dp-$dpSuffix"
        val peerDir = Files.createDirectories(stateDir.resolve("peers/$dpPeer"))
        val msg1 = buildJsonObject {
            put("seq", 1)
            put("at", 1)
            put("kind", "message")
            put("id", "msg-busy")
            put("auth", "token")
            put("from", buildJsonObject { put("name", "eli"); put("check", "registered") })
            put("text", "Please review PR #42")
        }
        val msg2 = buildJsonObject {
            put("seq", 2)
            put("at", 2)
            put("kind", "message")
            put("id", "msg-idle")
            put("auth", "token")
            put("from", buildJsonObject { put("name", "eli"); put("check", "registered") })
            put("text", "Wake up")
        }
        Files.writeString(peerDir.resolve("journal.jsonl"), "$msg1\n$msg2\n")
        val mailbox = PeerMailbox(PeerStore(tempDir.resolve("settings-peer")), stateDir, LogSink {})
        assertEquals(2L, mailbox.counts(dpPeer).unread)
        return DesktopPeerFixture(stateDir, xdg, cliId, dpPeer, peerDir, mailbox, chatFile)
    }

    private class ProjectThreadFixture(val peer: DesktopPeerFixture, val store: PeerStore) {
        val main = "local_${UUID.randomUUID()}"
        val mainCli = UUID.randomUUID().toString()
        val thread = peer.chatFile.fileName.toString().removeSuffix(".json")
        val dir: Path = peer.chatFile.resolveSibling(thread.removePrefix("local_").take(8))
        val audit: Path = dir.resolve("audit.jsonl")
        val journal: Path = peer.peerDir.resolve("journal.jsonl")

        fun writeParent(space: String = "space-123") {
            Files.writeString(
                peer.chatFile.resolveSibling("$main.json"),
                """{"sessionId":"$main","cliSessionId":"$mainCli","sessionType":"main_chat",""" +
                    """"spaceId":"$space","hostLoopMode":true,"isArchived":false}""",
            )
        }

        fun delivery(mailbox: PeerMailbox = peer.mailbox) = DesktopPeerDirectDelivery(
            steer = { null },
            mail = { mailbox },
            log = LogSink {},
            store = store,
            timing = DesktopDeliveryTiming(receiptWaitMs = 50L, steerStatusPollMs = 20L, unknownAuditWaitMs = 250L),
        )

        fun input(
            text: String,
            from: String = main,
            uuid: String = "in-thread",
            time: String = "2026-12-20T01:01:01Z",
        ) = buildJsonObject {
            put("type", "user")
            put("uuid", uuid)
            put("timestamp", time)
            put("origin", buildJsonObject { put("kind", "peer"); put("from", from) })
            val content = "<cross-session-message from=\"$from\">\n$text\n</cross-session-message>"
            put("message", buildJsonObject { put("content", content) })
        }.toString() + "\n"
    }

    private suspend fun threadFixture(): ProjectThreadFixture {
        val peer = desktopPeerFixture(tempDir.resolve("thread-state"), tempDir.resolve("thread-xdg"))
        val fixture = ProjectThreadFixture(peer, PeerStore(tempDir.resolve("thread-settings")))
        val cwd = Files.createDirectories(fixture.dir.resolve("host-cwd"))
        fixture.store.register(PeerRequest(peer.dpPeer, cwd = cwd.toString(), sendTo = listOf("*")), emptySet())
        Files.writeString(
            peer.chatFile,
            """{"sessionId":"${fixture.thread}","cliSessionId":"${peer.cliId}","spaceId":"space-123",""" +
                """"mainChatSessionId":"${fixture.main}","hostLoopMode":true,"isArchived":false}""",
        )
        Files.writeString(peer.chatFile.resolveSibling("spaces.json"), """{"spaces":[{"id":"space-123"}]}""")
        fixture.writeParent()
        val journal = Files.readString(fixture.journal)
            .replace(""""name":"eli"""", """"name":"Display Title","claimedName":"eli"""")
        Files.writeString(fixture.journal, journal)
        return fixture
    }

    @Test
    fun `only the recorded main can dispatch verified mail and only the target command start delivers it`() =
        UserHome.within(tempDir.resolve("thread-home")) {
            testApplication {
                val fx = threadFixture()
                fx.delivery().use { delivery ->
                    val rig = steerRig(fx.peer.stateDir, null, fx.peer.xdg, threads = delivery.threads)
                    routing { rig.routes.register(this) }
                    suspend fun poll(session: String, extra: String = "") = client.post("/hooks/steer/thread") {
                        header(HttpHeaders.Authorization, "Bearer ${rig.turnToken}")
                        contentType(ContentType.Application.Json)
                        setBody("""{"session":"$session","turn":"t1","timeout_ms":100$extra}""")
                    }
                    val held = CopyOnWriteArrayList<Pair<DeliveryStatus, String?>>()
                    delivery.deliver(fx.peer.dpPeer, "msg-busy", "eli", "Please review PR #42") { status, reason ->
                        held += status to reason
                    }
                    delivery.deliver(fx.peer.dpPeer, "msg-idle", "eli", "Wake up", null)
                    withTimeout(5_000L) { while (held.isEmpty()) yield() }
                    assertEquals(DeliveryStatus.HELD, held.first().first)
                    assertTrue(held.first().second.orEmpty().contains("main chat"))
                    assertEquals(HttpStatusCode.NoContent, poll(fx.peer.cliId).status)
                    fx.writeParent("unrelated")
                    assertEquals(HttpStatusCode.NoContent, poll(fx.mainCli).status)
                    fx.writeParent()
                    val dispatch = Json.parseToJsonElement(poll(fx.mainCli).bodyAsText()).jsonObject
                    assertEquals(fx.thread, dispatch.getValue("thread").jsonPrimitive.content)
                    val text = dispatch.getValue("text").jsonPrimitive.content
                    assertEquals("Message from the session eli (mail msg-busy):\n\nPlease review PR #42", text)
                    val id = dispatch.getValue("id")
                    assertEquals(HttpStatusCode.NoContent, poll(fx.mainCli, ""","id":$id,"refused":false""").status)
                    assertEquals(HttpStatusCode.NoContent, poll(fx.mainCli).status)
                    assertEquals(0L, fx.peer.mailbox.readCursor(fx.peer.dpPeer))
                    val start = """{"type":"command_lifecycle","command_uuid":"in-thread","state":"started"}"""
                    Files.writeString(fx.audit, fx.input(text) + start + "\n")
                    withTimeout(5_000L) { while (fx.peer.mailbox.readCursor(fx.peer.dpPeer) < 1) yield() }
                    assertEquals(DeliveryStatus.DELIVERED, held.last().first)
                    val next = Json.parseToJsonElement(poll(fx.mainCli).bodyAsText()).jsonObject
                    assertTrue(next.getValue("text").jsonPrimitive.content.contains("mail msg-idle"))
                    assertEquals(1L, fx.peer.mailbox.readCursor(fx.peer.dpPeer))
                }
            }
        }

    @Test
    fun `recovered thread mail survives refusal without retry on the same turn or bypassing an unverified row`() =
        UserHome.within(tempDir.resolve("thread-recovery")) {
            testApplication {
                val fx = threadFixture()
                fx.delivery().use { delivery ->
                    val rig = steerRig(fx.peer.stateDir, null, fx.peer.xdg, threads = delivery.threads)
                    routing { rig.routes.register(this) }
                    suspend fun request(turn: String, extra: String = "") = client.post("/hooks/steer/thread") {
                        header(HttpHeaders.Authorization, "Bearer ${rig.turnToken}")
                        contentType(ContentType.Application.Json)
                        setBody("""{"session":"${fx.mainCli}","turn":"$turn","timeout_ms":500$extra}""")
                    }
                    delivery.startRecovery()
                    val first = Json.parseToJsonElement(request("initial").bodyAsText()).jsonObject
                    request("initial", ""","id":${first["id"]},"refused":true""")
                    assertEquals(HttpStatusCode.NoContent, request("initial").status)
                    assertEquals(0L, fx.peer.mailbox.readCursor(fx.peer.dpPeer))
                    val valid = Files.readString(fx.journal)
                    Files.writeString(fx.journal, valid.replace("registered", "unknown"))
                    assertEquals(HttpStatusCode.NoContent, request("later").status)
                    Files.writeString(fx.journal, valid)
                    val next = Json.parseToJsonElement(request("later").bodyAsText()).jsonObject
                    assertEquals(first["text"], next["text"])
                    assertTrue(first["id"] != next["id"])
                }
            }
        }

    @Test
    fun `restart before the first audit row never reissues a lost handoff and still sees the late start`() =
        UserHome.within(tempDir.resolve("thread-in-flight")) {
            lateinit var fx: ProjectThreadFixture
            lateinit var text: String
            testApplication {
                fx = threadFixture()
                fx.delivery().use { first ->
                    val rig = steerRig(fx.peer.stateDir, null, fx.peer.xdg, threads = first.threads)
                    routing { rig.routes.register(this) }
                    first.startRecovery()
                    val sent = client.post("/hooks/steer/thread") {
                        header(HttpHeaders.Authorization, "Bearer ${rig.turnToken}")
                        contentType(ContentType.Application.Json)
                        setBody("""{"session":"${fx.mainCli}","turn":"old","timeout_ms":750}""")
                    }
                    assertEquals(HttpStatusCode.OK, sent.status)
                    text = Json.parseToJsonElement(sent.bodyAsText()).jsonObject.getValue("text").jsonPrimitive.content
                    assertTrue(text.contains("mail msg-busy"))
                    // The main chat got its ticket. Neither its callback nor Desktop's audit reached Splice.
                }
            }
            testApplication {
                val reopened = PeerMailbox(fx.store, fx.peer.stateDir, LogSink {})
                fx.delivery(reopened).use { restarted ->
                    val rig = steerRig(fx.peer.stateDir, null, fx.peer.xdg, threads = restarted.threads)
                    routing { rig.routes.register(this) }
                    suspend fun request() = client.post("/hooks/steer/thread") {
                        header(HttpHeaders.Authorization, "Bearer ${rig.turnToken}")
                        contentType(ContentType.Application.Json)
                        setBody("""{"session":"${fx.mainCli}","turn":"after","timeout_ms":750}""")
                    }
                    restarted.startRecovery()
                    assertEquals(HttpStatusCode.NoContent, request().status)
                    assertEquals(0L, fx.peer.mailbox.readCursor(fx.peer.dpPeer))
                    val start = """{"type":"command_lifecycle","command_uuid":"in-thread","state":"started"}"""
                    Files.writeString(fx.audit, fx.input(text) + start + "\n")
                    val next = Json.parseToJsonElement(request().bodyAsText()).jsonObject
                    assertTrue(next.getValue("text").jsonPrimitive.content.contains("mail msg-idle"))
                    assertEquals(1L, fx.peer.mailbox.readCursor(fx.peer.dpPeer))
                }
            }
        }

    @Test
    fun `a mail id reused after both journal files roll gets its own thread handoff`() =
        UserHome.within(tempDir.resolve("thread-roll")) {
            testApplication {
                val fx = threadFixture()
                val original = Files.readAllLines(fx.journal).first()
                fx.delivery().use { delivery ->
                    val rig = steerRig(fx.peer.stateDir, null, fx.peer.xdg, threads = delivery.threads)
                    routing { rig.routes.register(this) }
                    suspend fun dispatch() = client.post("/hooks/steer/thread") {
                        header(HttpHeaders.Authorization, "Bearer ${rig.turnToken}")
                        contentType(ContentType.Application.Json)
                        setBody("""{"session":"${fx.mainCli}","turn":"same","timeout_ms":750}""")
                    }.let { reply ->
                        assertEquals(HttpStatusCode.OK, reply.status)
                        Json.parseToJsonElement(reply.bodyAsText()).jsonObject
                    }

                    val queued = CompletableDeferred<Unit>()
                    delivery.deliver(fx.peer.dpPeer, "msg-busy", "eli", "Please review PR #42", null)
                    delivery.deliver(fx.peer.dpPeer, "msg-idle", "eli", "Wake up") { _, _ -> queued.complete(Unit) }
                    withTimeout(5_000L) { queued.await() }
                    val old = dispatch()
                    // Neither journal file retains the original message, but the main never returned its ticket.
                    Files.writeString(fx.journal, original.replace(""""seq":1""", """"seq":101""") + "\n")
                    delivery.deliver(fx.peer.dpPeer, "msg-busy", "eli", "Please review PR #42", null)
                    val fresh = dispatch()
                    assertEquals(old["text"], fresh["text"])
                    assertTrue(old.getValue("id") != fresh.getValue("id"))
                    assertEquals(0L, fx.peer.mailbox.readCursor(fx.peer.dpPeer))
                }
            }
        }

    @Test
    fun `a late thread start cannot read or confirm a new send under the same id`() =
        UserHome.within(tempDir.resolve("thread-late")) {
            testApplication {
                val fx = threadFixture()
                val dir = Files.createDirectories(fx.peer.stateDir.resolve("peers/eli"))
                val registration = fx.store.register(
                    PeerRequest("eli", dir.toString(), listOf("*")),
                    emptySet(),
                ) as PeerRegistration.Registered
                val key = Files.readString(registration.keyFile).trim()
                val principal = checkNotNull(fx.store.principal("Bearer $key"))
                val sessions = SessionRegistry(dir, RouteOfPid { SessionRoute.Unknown })
                val services = PeerServiceSource { PeerServices(mail = fx.peer.mailbox) }
                fx.delivery().use { delivery ->
                    val rig = steerRig(fx.peer.stateDir, null, fx.peer.xdg, threads = delivery.threads)
                    val parts = PeerParts(fx.store, sessions, null, services, LogSink {}, desktopDelivery = delivery)
                    val self = PeerSelfRoutes(parts)
                    routing {
                        rig.routes.register(this)
                        get("/api/peers/self/sent/{msgId}") { self.sent(call, principal) }
                    }
                    delivery.deliver(fx.peer.dpPeer, "msg-busy", "eli", "Please review PR #42", null)
                    val dispatch = client.post("/hooks/steer/thread") {
                        header(HttpHeaders.Authorization, "Bearer ${rig.turnToken}")
                        contentType(ContentType.Application.Json)
                        setBody("""{"session":"${fx.mainCli}","turn":"sent","timeout_ms":1000}""")
                    }
                    assertEquals(HttpStatusCode.OK, dispatch.status)
                    val payload = Json.parseToJsonElement(dispatch.bodyAsText()).jsonObject
                    val text = payload.getValue("text").jsonPrimitive.content
                    val at = Instant.parse("2026-12-20T01:02:00Z").toEpochMilli()
                    val replacement = Files.readAllLines(fx.journal).first()
                        .replace(""""seq":1""", """"seq":101""").replace(""""at":1""", """"at":$at""")
                    Files.writeString(fx.journal, "$replacement\n")
                    val target = """{"name":"${fx.peer.dpPeer}"}"""
                    val sent = """{"at":$at,"id":"msg-busy","to":$target,"bytes":20,"outcome":"submitted"}"""
                    Files.writeString(dir.resolve("outbox.jsonl"), "$sent\n")

                    fun start(uuid: String, time: String): String {
                        val row = """{"type":"command_lifecycle","command_uuid":"$uuid","state":"started",""" +
                            """"timestamp":"$time"}"""
                        return fx.input(text, uuid = uuid, time = time) + row + "\n"
                    }
                    val old = start("old", "2026-12-20T01:01:01Z")
                    Files.writeString(fx.audit, old)
                    withTimeout(5_000L) { while (fx.peer.mailbox.readCursor(fx.peer.dpPeer) == 0L) yield() }
                    assertEquals(1L, fx.peer.mailbox.readCursor(fx.peer.dpPeer))
                    val path = "/api/peers/self/sent/msg-busy"
                    suspend fun status() = Json.parseToJsonElement(client.get(path).bodyAsText()).jsonObject
                    assertEquals("accepted", status().getValue("status").jsonPrimitive.content)
                    Files.writeString(fx.audit, old + start("new", "2026-12-20T01:02:01Z"))
                    val current = status()
                    assertEquals("delivered", current.getValue("status").jsonPrimitive.content)
                    val receipt = current.getValue("receipt").jsonObject
                    assertEquals((at + 1_000).toString(), receipt.getValue("at").jsonPrimitive.content)
                }
            }
        }

    @Test
    fun `restart after a native enqueue waits for that command and then releases the next mail`() =
        UserHome.within(tempDir.resolve("thread-enqueued")) {
            testApplication {
                val fx = threadFixture()
                val first = "Message from the session eli (mail msg-busy):\n\nPlease review PR #42"
                val queued = """{"type":"command_lifecycle","command_uuid":"in-thread","state":"queued"}"""
                Files.writeString(fx.audit, fx.input(first) + queued + "\n")
                fx.delivery().use { delivery ->
                    val rig = steerRig(fx.peer.stateDir, null, fx.peer.xdg, threads = delivery.threads)
                    routing { rig.routes.register(this) }
                    suspend fun request() = client.post("/hooks/steer/thread") {
                        header(HttpHeaders.Authorization, "Bearer ${rig.turnToken}")
                        contentType(ContentType.Application.Json)
                        setBody("""{"session":"${fx.mainCli}","turn":"new-run","timeout_ms":750}""")
                    }
                    delivery.startRecovery()
                    assertEquals(HttpStatusCode.NoContent, request().status)
                    assertEquals(0L, fx.peer.mailbox.readCursor(fx.peer.dpPeer))
                    val start = """{"type":"command_lifecycle","command_uuid":"in-thread","state":"started"}"""
                    Files.writeString(fx.audit, start + "\n", java.nio.file.StandardOpenOption.APPEND)
                    val next = Json.parseToJsonElement(request().bodyAsText()).jsonObject
                    assertTrue(next.getValue("text").jsonPrimitive.content.contains("mail msg-idle"))
                    assertEquals(1L, fx.peer.mailbox.readCursor(fx.peer.dpPeer))
                }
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
        keys: KeyPair?,
        xdgConfigHome: Path? = null,
        controlPort: Int = 0,
        threads: DesktopThreadRelay? = null,
    ): SteerRig {
        Files.createDirectories(stateDir)
        if (keys != null) {
            val pubPem = "-----BEGIN PUBLIC KEY-----\n" +
                Base64.getEncoder().encodeToString(keys.public.encoded) +
                "\n-----END PUBLIC KEY-----\n"
            Files.writeString(stateDir.resolve("torad-code.pub"), pubPem)
        }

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
        val routes = DesktopRoutes(ports, guard, ClaudeLink(DaemonWrap { null }), threads = threads)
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
