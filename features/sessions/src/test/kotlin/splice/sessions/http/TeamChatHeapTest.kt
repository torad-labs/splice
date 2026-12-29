// NEW: Dec 29, 2026: a team's chat over HTTP when the daemon's memory runs out while the messages are put together: the
// read is refused, and the next one, once there is memory, holds the message that arrived in between.
package splice.sessions.http

import io.ktor.client.request.get
import io.ktor.client.statement.bodyAsText
import io.ktor.http.HttpStatusCode
import io.ktor.server.response.respond
import io.ktor.server.routing.get
import io.ktor.server.routing.routing
import io.ktor.server.testing.ApplicationTestBuilder
import io.ktor.server.testing.testApplication
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import splice.core.memory.HeapBudget
import splice.core.memory.HeapCapacityException
import splice.core.session.transcript.SentTexts
import splice.core.util.WallClock
import splice.sessions.activity.ActivityStores
import splice.sessions.activity.MessageEdge
import splice.sessions.http.teams.SentTextSource
import splice.sessions.http.teams.TeamReads
import splice.sessions.http.teams.TeamSource
import splice.storage.io.AsyncFileIo
import java.nio.file.Path

private const val HEAP_BYTES = 1_000_000L

// Enough messages that putting them together takes more than reading one more does.
private const val EARLIER = 40
private const val ROOM_FOR_ONE_MORE = 5_000L

class TeamChatHeapTest {
    @Test
    fun `a message read while memory ran out is in the next chat`(@TempDir root: Path) = testApplication {
        val heap = HeapBudget(HEAP_BYTES)
        val rig = TeamRig(root)
        val stores = ActivityStores(root.resolve("kept"), 7, "*", WallClock { AT }, heap = heap)
        chat(rig, stores)
        val path = "/api/teams/${rig.team().id}/chat"
        repeat(EARLIER) { send(stores, "toolu_$it") }
        assertEquals(EARLIER, messages(rig, client.get(path).bodyAsText()).size)

        val others = checkNotNull(heap.reserve(heap.available.value - ROOM_FOR_ONE_MORE))
        send(stores, "toolu_late")
        assertEquals(HttpStatusCode.ServiceUnavailable, client.get(path).status)

        others.close()
        val after = messages(rig, client.get(path).bodyAsText())
        assertEquals(EARLIER + 1, after.size, after.toString())
        assertTrue("said in toolu_late" in after, after.toString())
    }

    /** The chat as the control server mounts it, where a read that memory refuses is a 503. */
    private fun ApplicationTestBuilder.chat(rig: TeamRig, stores: ActivityStores) {
        val text = SentTextSource { _, _, ids ->
            SentTexts("transcript", ids.associateWith { "said in $it" }, emptySet())
        }
        val reads = TeamReads(TeamSource { rig.store }, rig.registry, { stores }, text, WallClock { AT })
        routing {
            get("/api/teams/{id}/chat") {
                try {
                    reads.chat(call.parameters["id"].orEmpty(), null).send(call)
                } catch (refused: HeapCapacityException) {
                    call.respond(HttpStatusCode.ServiceUnavailable, refused.message.orEmpty())
                }
            }
        }
    }

    private fun send(stores: ActivityStores, id: String) {
        stores.edges.record(MessageEdge(LEAD, "builder", AT, id, toSession = BUILDER))
        assertTrue(AsyncFileIo.drain())
    }

    private fun messages(rig: TeamRig, body: String): List<String> = rig.column(rig.json(body), "messages", "text")
}
