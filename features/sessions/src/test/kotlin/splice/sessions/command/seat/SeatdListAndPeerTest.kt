// NEW: Dec 29, 2026: what `splice session` makes of answers it can read only in part: a list of seats that names no
// seat, and a peer list that is none, or that holds the seat's name for a peer that does not run here.
package splice.sessions.command.seat

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.jsonObject
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import splice.core.util.JsonScalars
import java.nio.file.Path

class SeatdListAndPeerTest {
    @TempDir
    lateinit var dir: Path

    private val machine by lazy { SeatdMachine(dir) }

    @Test
    fun `a list that names no seats, or a seat with no name, is not reported as the sessions that run`() {
        val named = """{"seat":"worker-1","pid":7}"""
        for (result in listOf("{}", """{"seats":{}}""", """{"seats":[null]}""", """{"seats":[$named,{"pid":8}]}""")) {
            val ran = machine.session("echo '{\"ok\":true,\"command\":\"list\",\"result\":$result}'", "list")
            assertEquals(1, ran.code, "$result ${ran.out}")
            assertEquals(emptyList<String>(), ran.out, result)
            assertTrue("list" in ran.err.single() && "could not be read" in ran.err.single(), ran.err.toString())
        }
    }

    @Test
    fun `a machine with no seats has no active sessions`() {
        val ran = machine.session("echo '{\"ok\":true,\"command\":\"list\",\"result\":{\"seats\":[]}}'", "list")
        assertEquals(0, ran.code, ran.err.toString())
        assertEquals(listOf("no active sessions"), ran.out)
    }

    @Test
    fun `a resumed seat is attached only when its own peer is up on this machine`() {
        val down = """{"name":"worker-1","alive":false,"socket":null}"""
        val remote = """{"name":"worker-1","alive":true,"machine":"far-box"}"""
        val here = """{"name":"worker-1","alive":true,"socket":"/run/x/9.sock"}"""
        assertEquals(false to null, resumed("""{"peers":[]}"""))
        assertEquals(false to null, resumed("""{"peers":[$down]}"""))
        assertEquals(false to null, resumed("""{"peers":[$remote]}"""))
        assertEquals(true to "/run/x/9.sock", resumed("""{"peers":[$here]}"""))
        assertEquals(true to null, resumed("""{"peers":[{"name":"worker-1","alive":true,"socket":null}]}"""))
    }

    @Test
    fun `a peer list that cannot be read is said, not taken for a peer still attaching`() {
        for (peers in listOf("{}", "not json", """{"peers":{}}""")) {
            val ran = machine.session(RESUME, "resume", "worker-1", peers = peers)
            assertEquals(0, ran.code, ran.err.toString())
            assertEquals(listOf("resumed worker-1"), ran.out)
            assertTrue("peer status unavailable" in ran.err.single(), ran.err.toString())
        }
    }

    /** Whether `splice session resume --json` says the peer is attached, and the socket it names. */
    private fun resumed(peers: String): Pair<Boolean, String?> {
        val ran = machine.session(RESUME, "resume", "worker-1", "--json", peers = peers)
        assertEquals(0, ran.code, ran.err.toString())
        val doc = Json.parseToJsonElement(ran.out.single()).jsonObject
        return (doc["peerAttached"] == JsonPrimitive(true)) to JsonScalars.str(doc, "peerSocket")
    }
}

private const val RESUME = """echo '{"ok":true,"command":"resume","result":{"pid":9,"sessionId":"s-1"}}'"""
