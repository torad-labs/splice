// Oct 28, 2026: POST /api/peers and POST /api/peers/codex, as the daemon mounts them, over a real peer store.
// A register that repeats one already there answers it with 200 and the same session id and key file, where it
// was refused.
// POST /api/peers/codex: a Codex home where no app-server listens refuses every attach, a thread its Codex process
// hosts included, since no message could reach it. Rewritten Oct 28, 2026, when the hook route that had let a
// `--no-daemon` thread attach anyway was dropped.
package splice.app.control.peer

import io.ktor.client.HttpClient
import io.ktor.client.request.delete
import io.ktor.client.request.header
import io.ktor.client.request.post
import io.ktor.client.request.setBody
import io.ktor.client.statement.bodyAsText
import io.ktor.http.ContentType
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpStatusCode
import io.ktor.http.contentType
import io.ktor.server.routing.routing
import io.ktor.server.testing.testApplication
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonObject
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNotNull
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import splice.app.control.api.ControlAudit
import splice.app.control.mount.ControlGuard
import splice.core.config.Knob
import splice.core.failure.HeadVoice
import splice.core.util.JsonScalars
import splice.core.util.LogSink
import splice.head.admission.AdmissionErrorBody
import splice.http.ingress.HeapIngress
import splice.sessions.peer.store.DeliveryStatus
import splice.sessions.peer.store.PeerOutbox
import splice.sessions.peer.store.PeerOwnerProcesses
import splice.sessions.peer.store.PeerRequest
import splice.sessions.peer.store.PeerSender
import splice.sessions.peer.store.PeerStore
import splice.sessions.peer.store.SendOutcome
import splice.sessions.peercontrol.PeerHelpers
import splice.sessions.peercontrol.PeerParts
import splice.sessions.peercontrol.PeerServiceSource
import splice.sessions.peercontrol.PeerServices
import splice.sessions.peercontrol.RunningHelper
import splice.sessions.peerhost.PeerMailbox
import splice.sessions.peerhost.codex.CodexStandInAppServer
import splice.sessions.registry.RouteOfPid
import splice.sessions.registry.SessionRecord
import splice.sessions.registry.SessionRegistry
import splice.sessions.registry.SessionRoute
import splice.storage.config.MgmtKey
import splice.storage.config.StatePaths
import splice.upstream.memory.JvmHeap
import java.nio.file.Files
import java.nio.file.Path
import java.util.UUID

private const val THREAD = "019a2f6c-4b1e-7c3d-9e8f-0a1b2c3d4e5f"

class PeerRegistrationRoutesTest {
    private val log = LogSink { }

    /** No helper starts here: the route's answer is what this checks, not the helper's life. */
    private class NoHelpers : PeerHelpers {
        override suspend fun start(name: String): Long? = null

        override suspend fun stop(name: String) = Unit

        override fun reload(name: String) = Unit

        override fun running(name: String): RunningHelper? = null
    }

    /** No message leaves the daemon here. */
    private class NoOutbox : PeerOutbox {
        override suspend fun send(target: SessionRecord, text: String, sender: PeerSender, msgId: String?) =
            SendOutcome.Submitted("unused")

        override suspend fun receipt(
            toAddress: String,
            origMsgId: String,
            status: DeliveryStatus,
            detail: String?,
            sender: PeerSender,
        ): Boolean = false
    }

    // GOOD TEST: it caught a real mistake (Nov 28 to Dec 28, 2026).
    @Test
    fun `no thread attaches where no app-server listens, even one its Codex process hosts`(
        @TempDir dir: Path,
    ) = testApplication {
        val store = PeerStore(dir.resolve("settings"))
        val key = MgmtKey(StatePaths(baseOverride = dir.resolve("control")))
        val mount = PeersMount(parts(dir, store), guard(key, store))
        application { routing { mount.register(this) } }
        val home = dir.resolve("codex-home").toString()

        val cwd = dir.toString()
        val orphan = attach(client, key.get(), body(home, cwd, owner = null))
        assertEquals(HttpStatusCode.Conflict, orphan.first, orphan.second)
        assertNull(store.get("codex-$THREAD"), "a thread nothing could reach is not registered")

        val hosted = attach(client, key.get(), body(home, cwd, owner = owner()))
        assertEquals(HttpStatusCode.Conflict, hosted.first, hosted.second)
        assertNull(store.get("codex-$THREAD"), "a thread only its own process holds is not registered")
    }

    // Oct 30, 2026: a thread run by a Codex that is not its home's shared app-server (the ChatGPT desktop app's own, on
    // the same machine) attached with 201, its helper read "the app-server has not loaded the thread" and ended, and
    // the daemon revoked the peer 20 s later: the caller was told it had a peer, and no message could ever reach it.
    @Test
    fun `a thread the home's app-server has not loaded is refused, and one it has loaded attaches`(
        @TempDir dir: Path,
    ) = testApplication {
        val store = PeerStore(dir.resolve("settings"))
        val key = MgmtKey(StatePaths(baseOverride = dir.resolve("control")))
        val mount = PeersMount(parts(dir, store), guard(key, store))
        application { routing { mount.register(this) } }
        val home = dir.resolve("codex-home")
        val socket = home.resolve("app-server-control").resolve("app-server-control.sock")

        val elsewhere = CodexStandInAppServer(socket, THREAD, status = "notLoaded").use {
            attach(client, key.get(), body(home.toString(), dir.toString(), owner = owner()))
        }
        assertEquals(HttpStatusCode.Conflict, elsewhere.first, elsewhere.second)
        assertTrue("has not loaded the thread" in elsewhere.second, elsewhere.second)
        assertNull(store.get("codex-$THREAD"), "a thread no message could reach is not registered")

        Files.delete(socket)
        val loaded = CodexStandInAppServer(socket, THREAD).use {
            attach(client, key.get(), body(home.toString(), dir.toString(), owner = owner()))
        }
        assertEquals(HttpStatusCode.Created, loaded.first, loaded.second)
        assertNotNull(store.get("codex-$THREAD"), "a thread its app-server holds is a peer")
    }

    @Test
    fun `a register that repeats one answers 200 with the same peer, and the first answers 201`(
        @TempDir dir: Path,
    ) = testApplication {
        val store = PeerStore(dir.resolve("settings"))
        val key = MgmtKey(StatePaths(baseOverride = dir.resolve("control")))
        val mount = PeersMount(parts(dir, store), guard(key, store))
        application { routing { mount.register(this) } }
        val body = buildJsonObject {
            put("name", "grokbot")
            put("cwd", dir.toString())
        }.toString()

        val first = post(client, key.get(), "/api/peers", body)
        assertEquals(HttpStatusCode.Created, first.first, first.second)
        val again = post(client, key.get(), "/api/peers", body)
        assertEquals(HttpStatusCode.OK, again.first, again.second)
        val session = { reply: String -> JsonScalars.str(JsonScalars.objectOrNull(Json, reply), "sessionId") }
        assertEquals(session(first.second), session(again.second))
        val keyFile = JsonScalars.str(JsonScalars.objectOrNull(Json, again.second), "keyFile")
        assertEquals(store.keyFile("grokbot").toString(), keyFile)
    }

    @Test
    fun `an existing named peer keeps its identity through Codex attach and thread detach`(
        @TempDir dir: Path,
    ) = testApplication {
        val store = PeerStore(dir.resolve("settings"))
        store.register(PeerRequest("research", dir.toString(), listOf("reviewer")), emptySet())
        val original = requireNotNull(store.get("research"))
        val peerKey = Files.readString(store.keyFile("research"))
        val key = MgmtKey(StatePaths(baseOverride = dir.resolve("control")))
        val mount = PeersMount(parts(dir, store), guard(key, store))
        application { routing { mount.register(this) } }
        val home = dir.resolve("codex-home")
        val socket = home.resolve("app-server-control/app-server-control.sock")
        CodexStandInAppServer(socket, THREAD).use {
            val request = JsonObject(
                Json.decodeFromString<JsonObject>(body(home.toString(), dir.toString(), null)) +
                    ("peerName" to JsonPrimitive("research")),
            )
            val attached = attach(client, key.get(), request.toString())
            assertEquals(HttpStatusCode.Created, attached.first, attached.second)
            assertEquals("research", JsonScalars.str(JsonScalars.objectOrNull(Json, attached.second), "name"))
            assertEquals(original, store.get("research"))
            assertEquals(peerKey, Files.readString(store.keyFile("research")))
        }
        Files.delete(socket)
        CodexStandInAppServer(socket, THREAD).use {
            val again = attach(client, key.get(), body(home.toString(), dir.toString(), null))
            assertEquals(HttpStatusCode.OK, again.first, again.second)
            assertEquals(1, store.list().size)
        }
        val denied = client.delete("/api/peers/codex/$THREAD")
        assertEquals(HttpStatusCode.Unauthorized, denied.status)
        assertNotNull(store.get("research"))
        val detached = client.delete("/api/peers/codex/$THREAD") {
            header(HttpHeaders.Authorization, "Bearer ${key.get()}")
        }
        assertEquals(HttpStatusCode.OK, detached.status, detached.bodyAsText())
        assertNull(store.get("research"))
        assertTrue(store.codexThreads.isEmpty())
    }

    @Test
    fun `a Desktop project chat peer survives its CLI process exiting and retires only when archived or removed`(
        @TempDir dir: Path,
    ) = testApplication {
        val store = PeerStore(dir.resolve("settings"))
        val key = MgmtKey(StatePaths(baseOverride = dir.resolve("control")))
        val mount = PeersMount(parts(dir, store), guard(key, store))
        application { routing { mount.register(this) } }

        val acctDir = Files.createDirectories(dir.resolve("local-agent-mode-sessions/01234567/89abcdef"))
        val spaceId = "space-live"
        val spacesFile = acctDir.resolve("spaces.json")
        Files.writeString(spacesFile, """{"spaces":[{"id":"$spaceId","name":"Work"}]}""")

        fun createChat(shortPrefix: String): Triple<String, Path, Path> {
            val localId = "local_$shortPrefix-0000-0000-0000-000000000000"
            val chatFile = acctDir.resolve("$localId.json")
            val hostCwd = Files.createDirectories(acctDir.resolve("$shortPrefix/host-cwd"))
            Files.writeString(
                chatFile,
                """{"sessionId":"$localId","spaceId":"$spaceId","hostLoopMode":true,"isArchived":false}""",
            )
            val suffix = UUID.nameUUIDFromBytes("$chatFile:\"$spaceId\"".toByteArray())
                .toString().replace("-", "").take(28)
            return Triple("dp-$suffix", chatFile, hostCwd)
        }

        val (archivedPeer, archivedFile, archivedCwd) = createChat("11111111")
        val (deletedPeer, deletedFile, deletedCwd) = createChat("22222222")
        val (spacePeer, _, spaceCwd) = createChat("33333333")

        // Spawn a real short-lived child process to register as the legacy native owner, then let it exit.
        val child = ProcessBuilder("sh", "-c", "read _").start()
        try {
            val childOwner = checkNotNull(PeerOwnerProcesses().capture(child.pid()))
            val ownerJson = buildJsonObject {
                put("pid", childOwner.pid)
                put("procStart", childOwner.procStart)
                put("pidDomain", childOwner.pidDomain)
            }
            for ((peer, cwd) in listOf(archivedPeer to archivedCwd, deletedPeer to deletedCwd, spacePeer to spaceCwd)) {
                val reg = buildJsonObject {
                    put("name", peer)
                    put("cwd", cwd.toString())
                    put("owner", ownerJson)
                }.toString()
                val (status, text) = post(client, key.get(), "/api/peers", reg)
                assertEquals(HttpStatusCode.Created, status, text)
            }
            child.outputStream.close()
            child.waitFor()
        } finally {
            child.destroyForcibly()
        }

        // Prune must keep all three while their chats and space are unarchived, even though the owner PID is dead.
        val (keepStatus, keepBody) = post(client, key.get(), "/api/peers/prune", "{}")
        assertEquals(HttpStatusCode.OK, keepStatus, keepBody)
        assertNotNull(store.get(archivedPeer), "unarchived dp- peer must survive dead owner")
        assertNotNull(store.get(deletedPeer), "unarchived dp- peer must survive dead owner")
        assertNotNull(store.get(spacePeer), "unarchived dp- peer must survive dead owner")

        // Archiving one chat and deleting another revokes only those two.
        Files.writeString(
            archivedFile,
            """{"sessionId":"local_11111111-0000-0000-0000-000000000000","spaceId":"$spaceId","isArchived":true}""",
        )
        Files.delete(deletedFile)
        val (pruneStatus, pruneBody) = post(client, key.get(), "/api/peers/prune", "{}")
        assertEquals(HttpStatusCode.OK, pruneStatus, pruneBody)
        assertNull(store.get(archivedPeer), "archived dp- peer must be revoked")
        assertNull(store.get(deletedPeer), "deleted dp- peer must be revoked")
        assertNotNull(store.get(spacePeer), "unarchived sibling dp- peer must stay")

        // Archiving the parent space revokes the remaining chat.
        Files.writeString(spacesFile, """{"spaces":[{"id":"$spaceId","name":"Work","archivedAt":1700000000000}]}""")
        val (spacePruneStatus, spacePruneBody) = post(client, key.get(), "/api/peers/prune", "{}")
        assertEquals(HttpStatusCode.OK, spacePruneStatus, spacePruneBody)
        assertNull(store.get(spacePeer), "dp- peer in archived space must be revoked")
    }

    private fun parts(dir: Path, store: PeerStore): PeerParts {
        val sessions = Files.createDirectories(dir.resolve("sessions"))
        val services = PeerServices(NoHelpers(), PeerMailbox(store, dir.resolve("state"), log))
        val registry = SessionRegistry(sessions, RouteOfPid { SessionRoute.Unknown })
        return PeerParts(store, registry, NoOutbox(), PeerServiceSource { services }, log)
    }

    private fun guard(key: MgmtKey, store: PeerStore) = ControlGuard(
        key,
        ControlAudit(log),
        log,
        HeapIngress(
            JvmHeap.budget,
            { Knob.MAX_REQUEST_BYTES.count().toInt() },
            AdmissionErrorBody(HeadVoice("splice", loginCommand = null)),
            readIdleMs = { Knob.INGRESS_READ_IDLE_MS.count() },
        ),
        peers = store,
    )

    /** The Gradle worker's parent stands for the Codex process that hosts the thread: a live process of this user. */
    private fun owner(): JsonObject {
        val pid = ProcessHandle.current().parent().orElseThrow().pid()
        val process = checkNotNull(PeerOwnerProcesses().capture(pid))
        return buildJsonObject {
            put("pid", process.pid)
            put("procStart", process.procStart)
            put("pidDomain", process.pidDomain)
        }
    }

    private fun body(home: String, cwd: String, owner: JsonObject?): String = buildJsonObject {
        put("thread", THREAD)
        put("home", home)
        put("cwd", cwd)
        if (owner != null) putJsonObject("owner") { owner.forEach { (name, value) -> put(name, value) } }
    }.toString()

    private suspend fun attach(client: HttpClient, key: String, body: String): Pair<HttpStatusCode, String> =
        post(client, key, "/api/peers/codex", body)

    private suspend fun post(
        client: HttpClient,
        key: String,
        path: String,
        body: String,
    ): Pair<HttpStatusCode, String> {
        val reply = client.post(path) {
            header(HttpHeaders.Authorization, "Bearer $key")
            contentType(ContentType.Application.Json)
            setBody(body)
        }
        return reply.status to reply.bodyAsText()
    }
}
