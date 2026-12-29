// NEW: Dec 29, 2026 — a prune and a Codex detach choose a peer first and revoke it after. What changes in between
// counts: a peer that got mail stays with its mail, and a name another thread took over stays attached to it.
package splice.sessions.peercontrol

import io.ktor.client.request.delete
import io.ktor.client.request.post
import io.ktor.client.request.setBody
import io.ktor.client.statement.bodyAsText
import io.ktor.http.HttpStatusCode
import io.ktor.server.routing.delete
import io.ktor.server.routing.routing
import io.ktor.server.testing.testApplication
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.launch
import kotlinx.coroutines.runInterruptible
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNotNull
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import splice.sessions.peer.codex.CodexBinding
import splice.sessions.peer.codex.CodexRequest
import splice.sessions.peer.store.PeerIoGuard
import splice.sessions.peer.store.PeerStore
import java.nio.file.Files
import java.nio.file.Path
import java.util.concurrent.CountDownLatch

class PeerRevokeRaceTest {
    @TempDir
    lateinit var dir: Path

    private val rig by lazy { PeerRouteRig(dir) }

    /** Runs [meanwhile] while [first]'s helper stops, which takes a real one up to five seconds. */
    private class WhileStopping(private val first: String, private val meanwhile: suspend () -> Unit) : PeerHelpers {
        override suspend fun start(name: String): Long? = null

        override suspend fun stop(name: String) {
            if (name == first) meanwhile()
        }

        override fun reload(name: String) = Unit

        override fun running(name: String): RunningHelper? = null
    }

    @Test
    fun `a stale peer that gets mail while the prune runs stays, and only what the prune removed is reported`() =
        testApplication {
            rig.quietPeers("a-quiet", "b-mailed", "c-gone")
            rig.helpers = WhileStopping("a-quiet") {
                rig.mailTo("b-mailed")
                rig.store.revoke("c-gone")
            }
            rig.serve(this)

            val reply = client.post("/api/peers/prune") { setBody("""{"staleDays": 7, "purge": true}""") }

            assertEquals(HttpStatusCode.OK, reply.status, reply.bodyAsText())
            val pruned = Json.parseToJsonElement(reply.bodyAsText()).jsonObject.getValue("pruned").jsonArray
            assertEquals(listOf("a-quiet"), pruned.map { it.jsonPrimitive.content })
            assertNull(rig.store.get("a-quiet"))
            assertNotNull(rig.store.get("b-mailed"), "the peer that got mail is still registered")
            assertTrue(Files.exists(rig.journal("b-mailed")), "its mail is still there")
        }

    /** Holds the store's lock in a rotate of the peer `holder` until the latch opens, so what comes meanwhile queues
     *  in the order it came. */
    private suspend fun CoroutineScope.holdStore(store: PeerStore): CountDownLatch {
        val held = CountDownLatch(1)
        val release = CountDownLatch(1)
        store.folder.ioGuard = PeerIoGuard { _, path ->
            if (path.startsWith(store.dir("holder"))) {
                held.countDown()
                release.await()
            }
        }
        launch(Dispatchers.IO) { store.rotate("holder") }
        runInterruptible(Dispatchers.IO) { held.await() }
        return release
    }

    @Test
    fun `a detach leaves the name alone once another thread has taken it over`() = testApplication {
        val store = rig.store
        rig.peer("holder")
        rig.peer("research")
        store.attachCodex(attach(ENDING))
        assertEquals(ENDING, store.codexThreads["research"]?.thread)
        val manage = rig.routes()
        application {
            routing {
                delete("/api/peers/codex/{thread}") {
                    coroutineScope {
                        val release = holdStore(store)
                        launch(start = CoroutineStart.UNDISPATCHED) { store.revoke("research") }
                        launch(start = CoroutineStart.UNDISPATCHED) { rig.peer("research") }
                        launch(start = CoroutineStart.UNDISPATCHED) { store.attachCodex(attach(NEXT)) }
                        // Runs up to the store's lock: it has found the thread's peer before the three above go.
                        launch(start = CoroutineStart.UNDISPATCHED) { manage.detachCodex(call) }
                        release.countDown()
                    }
                }
            }
        }

        val reply = client.delete("/api/peers/codex/$ENDING?purge=true")

        assertEquals(NEXT, store.codexThreads["research"]?.thread, "the next thread is still attached")
        assertEquals(HttpStatusCode.NotFound, reply.status, reply.bodyAsText())
    }

    private fun attach(thread: String): CodexRequest =
        CodexRequest(CodexBinding(thread, dir.toString(), null), dir.toString(), "research")
}

private const val ENDING = "019a2f6c-4b1e-7c3d-9e8f-0a1b2c3d4e5f"
private const val NEXT = "019a2f6c-4b1e-7c3d-9e8f-0a1b2c3d4e60"
