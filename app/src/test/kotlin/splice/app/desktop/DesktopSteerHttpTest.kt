// End-to-end HTTP tests for Desktop mid-turn signed steering:
// - Ed25519 `splice-cowork/v1` signature verification, one-time ID idempotency and conflict rejection.
// - Delivery states (`handed`, `entered`, `missed`, `not_active`, `unknown`) via `/api/desktop/steer`,
//   `/api/desktop/steer/{id}`, `/hooks/steer/next`, `/hooks/steer/receipt`, and `/hooks/steer/idle`.
// - No pending queue when nobody is listening (grace wait catches brief poll gaps; otherwise `not_active`).
// - No plaintext message text stored in `desktop-steer.json` (digests only).
// - `DesktopSteerMod` gates on `torad-code.pub`, respects explicit `false`, and leaves unreadable JSON untouched.
package splice.app.desktop

import io.ktor.client.HttpClient
import io.ktor.client.request.get
import io.ktor.client.request.header
import io.ktor.client.request.post
import io.ktor.client.request.setBody
import io.ktor.client.statement.HttpResponse
import io.ktor.client.statement.bodyAsText
import io.ktor.http.ContentType
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpStatusCode
import io.ktor.http.contentType
import io.ktor.server.application.ApplicationCall
import io.ktor.server.response.respondText
import io.ktor.server.routing.routing
import io.ktor.server.testing.testApplication
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.withTimeoutOrNull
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
import splice.core.util.Utf8Digest
import splice.core.util.WallClock
import splice.desktop.ProviderLogin
import splice.desktop.setup.DesktopAppLibrary
import splice.desktop.steer.DesktopPeerDirectDelivery
import splice.desktop.steer.DesktopProjectOrigin
import splice.desktop.steer.DesktopSteer
import splice.desktop.steer.DesktopSteerMod
import splice.desktop.steer.DesktopThreadRelay
import splice.desktop.steer.ProjectOrigin
import splice.desktop.steer.SignedSteerPaths
import splice.head.GatewayTurn
import splice.sessions.peer.journal.PeerJournal
import splice.sessions.peer.store.DeliveryStatus
import splice.sessions.peer.store.PeerStore
import splice.sessions.peercontrol.DesktopPeerReceipt
import splice.sessions.peercontrol.ReceiptOutcome
import splice.sessions.peerhost.PeerMailbox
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
import java.util.UUID
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger

internal class DesktopSteerHttpTest : DesktopSteerHttpFixture() {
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
    fun `a poll picked for a message waits for it past its own time limit`() = claims("late") { calls, stall ->
        val poll = calls.held(this, timeoutMs = 200L)
        val sent = async(Dispatchers.IO) { calls.send() }
        stall.awaitRecording()
        withContext(Dispatchers.IO) { withTimeoutOrNull(1_000L) { poll.join() } }
        stall.release()

        assertEquals("handed", sent.await().field("delivery"))
        assertEquals(CLAIM_ID, poll.await().field("id"))
    }

    @Test
    fun `the same message sent twice at once is given to one poll only`() = claims("twice") { calls, stall ->
        val first = calls.held(this, timeoutMs = 30_000L)
        val sent = async(Dispatchers.IO) { calls.send() }
        stall.awaitRecording()
        val second = calls.held(this, timeoutMs = 30_000L)
        assertEquals("handed", calls.send().field("status"))
        stall.release()

        assertEquals("duplicate", sent.await().field("status"))
        assertEquals(HttpStatusCode.NoContent, first.await().status)
        assertEquals(CLAIM_ID, second.await().field("id"))
    }

    @Test
    fun `a message handed over late is never given out again while handed or unknown`() =
        claims("again") { calls, stall ->
            val poll = calls.held(this, timeoutMs = 200L)
            val sent = async(Dispatchers.IO) { calls.send() }
            stall.awaitRecording()
            withContext(Dispatchers.IO) { withTimeoutOrNull(1_000L) { poll.join() } }
            stall.release()
            assertEquals("handed", sent.await().field("status"))

            for (state in listOf("handed", "unknown")) {
                if (state == "unknown") assertEquals(HttpStatusCode.OK, calls.receipt(state).status)
                val next = calls.held(this, timeoutMs = 500L)
                val again = calls.send()
                assertEquals(listOf("duplicate", state), listOf(again.field("status"), again.field("delivery")))
                assertEquals(HttpStatusCode.NoContent, next.await().status, "nothing is given out while $state")
            }
        }

    @Test
    fun `a poll picked for a message that could not be recorded is let go`() {
        // A folder that is not empty stands where the mailbox keeps its record.
        val record = StatePaths(baseOverride = tempDir.resolve("state-unrecorded")).desktopSteerFile
        Files.createDirectories(record.resolve("in-the-way"))
        claims("unrecorded") { calls, stall ->
            stall.release()
            val poll = calls.held(this, timeoutMs = 30_000L)
            assertEquals(HttpStatusCode.InternalServerError, calls.send().status)
            assertEquals(HttpStatusCode.NoContent, poll.await().status)
        }
    }

    /** [block] against a mailbox that stalls as it records its first handoff. */
    private fun claims(name: String, block: suspend CoroutineScope.(SteerCalls, StalledRecord) -> Unit) =
        UserHome.within(tempDir.resolve("home-$name")) {
            testApplication {
                val keys = generateEd25519()
                val stall = StalledRecord()
                val rig = steerRig(tempDir.resolve("state-$name"), keys, clock = stall)
                routing { rig.routes.register(this) }
                val signature = sign(keys, CLAIM_TARGET, CLAIM_ID, CLAIM_TEXT)
                val message = steerPayload(CLAIM_TARGET, CLAIM_ID, CLAIM_TEXT, signature)
                coroutineScope { block(SteerCalls(client, rig, message), stall) }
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
                    DesktopPeerReceipt { status, _ ->
                        receipts += id to status
                        ReceiptOutcome.SENT
                    }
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

    @Test
    fun `ended Project resumes once, redirects stale prompts and returns a fresh host to local input`() =
        UserHome.within(tempDir.resolve("owner-home")) {
            testApplication {
                val state = tempDir.resolve("owner-state")
                val xdg = tempDir.resolve("owner-xdg")
                val keys = generateEd25519()
                val cli = UUID.randomUUID().toString()
                val local = managedChat(xdg, cli)
                val rig = steerRig(state, keys, xdg, controlPort = 3096)
                routing { rig.routes.register(this) }

                suspend fun event(fields: String, token: String = rig.turnToken) =
                    client.post("/hooks/steer/project-owner") {
                        header(HttpHeaders.Authorization, "Bearer $token")
                        contentType(ContentType.Application.Json)
                        setBody("""{"session":"$cli","host":"h",$fields}""")
                    }

                val open = """"action":"open","status":"idle""""
                assertEquals(HttpStatusCode.Unauthorized, event(open, "wrong").status)
                val id = "phone-first"
                val text = "From the phone"
                suspend fun send() = client.post("/api/desktop/steer") {
                    header(HttpHeaders.Authorization, "Bearer ${rig.mgmtToken}")
                    contentType(ContentType.Application.Json)
                    setBody(steerPayload(local, id, text, sign(keys, local, id, text)))
                }
                suspend fun sendStatus() = Json.parseToJsonElement(send().bodyAsText()).jsonObject
                    .getValue("status").jsonPrimitive.content
                assertEquals("handed", sendStatus())
                assertEquals("duplicate", sendStatus())
                val launch = Json.parseToJsonElement(Files.readString(state.resolve("project-runs/$cli.json")))
                    .jsonObject.getValue("launch").jsonPrimitive.content
                suspend fun entered(): String {
                    val input = Json.parseToJsonElement(Files.readString(xdg.resolve("input.json")))
                        .jsonObject.getValue("action").jsonObject
                    val uuid = input.getValue("id").jsonPrimitive.content
                    val receipt = """"action":"receipt","launch":"$launch","id":"$uuid","status":"entered""""
                    assertEquals(HttpStatusCode.OK, event(receipt).status)
                    return uuid
                }
                val original = entered()
                val status = client.get("/api/desktop/steer/$id") {
                    header(HttpHeaders.Authorization, "Bearer ${rig.mgmtToken}")
                }
                assertTrue(status.bodyAsText().contains("entered"))
                assertTrue(event(open).bodyAsText().contains("ok"))
                val typed = """"action":"prompt","id":"typed","text":"Also typed","tip":"old""""
                assertTrue(event(typed).bodyAsText().contains("sent"))
                val latest = entered()
                assertTrue(Files.readString(xdg.resolve("input.json")).contains("Also typed"))
                val idle = """"action":"idle","launch":"$launch","tip":"latest","last":"$latest""""
                event(idle.replace(latest, original))
                assertTrue(Files.readString(state.resolve("project-runs/$cli.json")).contains(launch))
                val journal = xdg.resolve("journal.ndjson")
                val started = """{"fact":"taskStarted","payload":{"task":"shell"}}""" + "\n"
                Files.writeString(journal, started)
                event(idle)
                assertTrue(Files.readString(state.resolve("project-runs/$cli.json")).contains(launch))
                Files.writeString(journal, started + started.replace("taskStarted", "taskEnded"))
                assertEquals(HttpStatusCode.OK, event(idle).status)
                val fresh = typed.replace("old", "latest")
                assertTrue(event(fresh).bodyAsText().contains("local"))
                assertFalse(Files.readString(state.resolve("desktop-steer.json")).contains(text))
            }
        }

    private fun managedChat(xdg: Path, cli: String): String {
        val profile = xdg.resolve("Claude-3p")
        val org = profile.resolve("local-agent-mode-sessions/12345678/01234567")
        val local = "local_${UUID.randomUUID()}"
        val dir = org.resolve(local.removePrefix("local_").take(8))
        Files.createDirectories(dir.resolve("host-cwd"))
        val transcript = Files.createDirectories(dir.resolve(".claude/projects/session"))
        Files.writeString(transcript.resolve("$cli.jsonl"), """{"type":"user","uuid":"old"}""")
        Files.writeString(org.resolve("spaces.json"), """{"spaces":[{"id":"space"}]}""")
        Files.writeString(
            org.resolve("$local.json"),
            """{"sessionId":"$local","cliSessionId":"$cli","spaceId":"space","hostLoopMode":true,"model":"test"}""",
        )
        Files.writeString(
            dir.resolve("audit.jsonl"),
            """{"subtype":"init","session_id":"$cli","claude_code_version":"2.1.358"}""",
        )
        val runtime = Files.createDirectories(profile.resolve("claude-code/2.1.358/build"))
        val script = "#!/bin/sh\nexit 1\n"
        Files.writeString(runtime.resolve("claude"), script).toFile().setExecutable(true)
        val hash = Utf8Digest().of(script)
        Files.writeString(runtime.resolve(".payload"), """{"size":${script.length},"sha256":"$hash"}""")
        val bin = Files.createDirectories(xdg.resolve("bin"))
        Files.writeString(bin.resolve("seatd-pipe"), script).toFile().setExecutable(true)
        Files.writeString(xdg.resolve("journal.ndjson"), "")
        Files.writeString(bin.resolve("seatd"), managedClient(xdg)).toFile().setExecutable(true)
        return local
    }

    private fun managedClient(xdg: Path): String = """
        #!/bin/sh
        set -eu
        req=${'$'}(cat)
        case "${'$'}req" in
          *'"op":"action"'*)
            case "${'$'}req" in *'"kind":"input"'*) printf %s "${'$'}req" > '$xdg/input.json';; esac
            echo '{"ok":true,"result":{"receipt":{"outcome":"accepted"}}}';;
          *'"op":"retire"'*) echo '{"ok":true,"result":{"status":"settled"}}';;
          *)
            echo '{"ok":true,"result":{"launchKey":"key","session":"project","seat":"worker","status":"ready",
            "source":"stream","child":12,"generation":1,"episode":"test","directory":"$xdg"}}';;
        esac
    """.trimIndent()

    @Test
    fun `idle before a missed handoff offers the unread ID again without skipping the next one`() =
        UserHome.within(tempDir.resolve("home-idle")) {
            testApplication {
                val fx = desktopPeerFixture(tempDir.resolve("state-idle"), tempDir.resolve("xdg-idle"))
                val rig = steerRig(fx.stateDir, generateEd25519(), xdgConfigHome = fx.xdg)
                routing { rig.routes.register(this) }
                val delivery = DesktopPeerDirectDelivery({ rig.steer }, { fx.mailbox }, LogSink {})
                delivery.use {
                    delivery.startRecovery()
                    coroutineScope {
                        val first = async { rig.steer.takeNext(fx.cliId, 5_000L) }
                        rig.steer.awaitWaiting(fx.cliId, first)
                        delivery.deliver(fx.dpPeer, "msg-busy", "eli", "Please review PR #42", null)
                        val original = requireNotNull(first.await())
                        val idle = client.post("/hooks/steer/project-owner") {
                            header(HttpHeaders.Authorization, "Bearer ${rig.turnToken}")
                            contentType(ContentType.Application.Json)
                            setBody(
                                """{"session":"${fx.cliId}","host":"main","action":"state","status":"idle"}""",
                            )
                        }
                        val route = Json.parseToJsonElement(idle.bodyAsText()).jsonObject.getValue("route")
                        assertEquals("ok", route.jsonPrimitive.content)
                        val again = async { rig.steer.takeNext(fx.cliId, 5_000L) }
                        rig.steer.awaitWaiting(fx.cliId, again)
                        rig.steer.recordReceipt(original.id, splice.desktop.steer.SteerDelivery.MISSED)
                        val offered = requireNotNull(again.await())
                        assertEquals(original.id, offered.id)
                        assertFalse(offered.asUser)
                        assertEquals(0L, fx.mailbox.readCursor(fx.dpPeer))
                        rig.steer.recordReceipt(offered.id, splice.desktop.steer.SteerDelivery.ENTERED)
                        withTimeout(5_000L) { while (fx.mailbox.readCursor(fx.dpPeer) != 1L) yield() }
                        assertEquals(1L, fx.mailbox.counts(fx.dpPeer).unread)
                    }
                }
            }
        }
}

internal abstract class DesktopSteerHttpFixture {
    @TempDir
    lateinit var temp: Path

    // Project chat and CLI discovery require real paths. macOS can give JUnit a directory under a symlink.
    protected val tempDir: Path by lazy { temp.toRealPath() }
    private val listSerializer = ListSerializer(String.serializer())

    protected data class DesktopPeerFixture(
        val stateDir: Path,
        val xdg: Path,
        val cliId: String,
        val dpPeer: String,
        val peerDir: Path,
        val mailbox: PeerMailbox,
        val chatFile: Path,
    )

    protected fun desktopPeerFixture(stateDir: Path, xdg: Path): DesktopPeerFixture {
        val orgDir = xdg.resolve("claude-splice/Claude-3p/local-agent-mode-sessions/acct1/org1")
        Files.createDirectories(orgDir)
        val localId = "local_${UUID.randomUUID()}"
        val cliId = UUID.randomUUID().toString()
        val spaceId = "space-123"
        val chatFile = orgDir.resolve("$localId.json")
        Files.createDirectories(orgDir.resolve(localId.removePrefix("local_").take(8)).resolve("host-cwd"))
        Files.writeString(
            chatFile,
            """{"sessionId":"$localId","cliSessionId":"$cliId","spaceId":"$spaceId","hostLoopMode":true,"model":"m"}""",
        )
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

    internal data class SteerRig(
        val routes: DesktopRoutes,
        val steer: DesktopSteer,
        val mgmtToken: String,
        val turnToken: String,
    )

    protected suspend fun steerRig(
        stateDir: Path,
        keys: KeyPair?,
        xdgConfigHome: Path? = null,
        controlPort: Int = 0,
        clock: WallClock = WallClock(System::currentTimeMillis),
        threads: DesktopThreadRelay? = null,
        projectOrigin: ProjectOrigin = DesktopProjectOrigin(),
    ): SteerRig {
        Files.createDirectories(stateDir)
        if (keys != null) {
            val pubPem = "-----BEGIN PUBLIC KEY-----\n" +
                Base64.getEncoder().encodeToString(keys.public.encoded) +
                "\n-----END PUBLIC KEY-----\n"
            Files.writeString(stateDir.resolve("torad-code.pub"), pubPem)
        }

        val env = EnvReader { name ->
            when (name) {
                "XDG_CONFIG_HOME" -> xdgConfigHome?.toString()
                "PATH" -> xdgConfigHome?.resolve("bin")?.toString()
                else -> null
            }
        }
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
            steerClock = clock,
        )
        val rosters = ModelRosters(statePaths, log, EndpointModels(statePaths.envReader))
        daemon.open(
            providers = ServingProviders { listOf(provider) },
            desktopOnly = ServingProviders { emptyList() },
            controlPort = controlPort,
            rosters = rosters,
            poolRosters = PoolCatalogRosters(emptyMap()) { null },
            projectOrigin = projectOrigin,
        )
        val ports = FixturePorts().also { it.desktop = daemon }
        val guard = ControlAuth(mgmtKey, log = {}).guard()
        val routes = DesktopRoutes(
            ports,
            guard,
            ClaudeLink(DaemonWrap { null }),
            threads = threads,
            projectOrigin = projectOrigin,
        )
        return SteerRig(routes, requireNotNull(daemon.opened?.steer), mgmtKey.get(), turnKey.get())
    }

    protected fun generateEd25519(): KeyPair = KeyPairGenerator.getInstance("Ed25519").generateKeyPair()

    protected fun sign(keys: KeyPair, target: String, id: String, text: String): String {
        val payload = Json.encodeToString(listSerializer, listOf("splice-cowork/v1", target, id, text))
            .toByteArray(Charsets.UTF_8)
        val signer = Signature.getInstance("Ed25519")
        signer.initSign(keys.private)
        signer.update(payload)
        return Base64.getEncoder().encodeToString(signer.sign())
    }

    protected fun steerPayload(target: String, id: String, text: String, signature: String): String =
        buildJsonObject {
            put("target", target)
            put("id", id)
            put("text", text)
            put("signature", signature)
        }.toString()
}

/** One signed [message] for one chat, sent as Torad Code sends it and polled for as the chat's session mod does. */
private class SteerCalls(
    private val client: HttpClient,
    private val rig: DesktopSteerHttpFixture.SteerRig,
    private val message: String,
) {
    suspend fun send(): HttpResponse = client.post("/api/desktop/steer") {
        header(HttpHeaders.Authorization, "Bearer ${rig.mgmtToken}")
        contentType(ContentType.Application.Json)
        setBody(message)
    }

    suspend fun receipt(status: String): HttpResponse = client.post("/hooks/steer/receipt") {
        header(HttpHeaders.Authorization, "Bearer ${rig.turnToken}")
        contentType(ContentType.Application.Json)
        setBody("""{"id":"$CLAIM_ID","status":"$status"}""")
    }

    /** A poll the mailbox holds by the time this returns. */
    suspend fun held(scope: CoroutineScope, timeoutMs: Long): Deferred<HttpResponse> {
        val poll = scope.async(Dispatchers.IO) {
            client.get("/hooks/steer/next?session=$CLAIM_TARGET&timeout_ms=$timeoutMs") {
                header(HttpHeaders.Authorization, "Bearer ${rig.turnToken}")
            }
        }
        rig.steer.awaitWaiting(CLAIM_TARGET, poll)
        return poll
    }
}

/** A clock that holds the mailbox as it records its first handoff, until [release]. The mailbox reads it for the poll,
 *  then for the duplicate check, the pick and the record: that fourth read is the one held. */
private class StalledRecord : WallClock {
    private val reads = AtomicInteger()
    private val recording = CountDownLatch(1)
    private val released = CountDownLatch(1)

    override fun invoke(): Long {
        if (reads.incrementAndGet() == RECORD_READ) {
            recording.countDown()
            check(released.await(CLAIM_WAIT_S, TimeUnit.SECONDS)) { "the record was never let through" }
        }
        return 1_000L
    }

    fun awaitRecording() = assertTrue(recording.await(CLAIM_WAIT_S, TimeUnit.SECONDS), "nothing was recorded")

    fun release() = released.countDown()
}

private suspend fun HttpResponse.field(name: String): String? {
    val text = bodyAsText()
    assertEquals(HttpStatusCode.OK, status, text)
    return Json.parseToJsonElement(text).jsonObject[name]?.jsonPrimitive?.content
}

private const val CLAIM_TARGET = "cli-session-claim"
private const val CLAIM_ID = "steer-claim"
private const val CLAIM_TEXT = "Please look"
private const val RECORD_READ = 4
private const val CLAIM_WAIT_S = 10L
