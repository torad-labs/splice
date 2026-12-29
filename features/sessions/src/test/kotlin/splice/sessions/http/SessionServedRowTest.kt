// NEW: Oct 11, 2026 — with reading off, a session still names the model splice served it, so Continue on leaves that
// model out of its menu and keeps it as the move's "from".
package splice.sessions.http

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.boolean
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import splice.core.session.transcript.SessionTail
import java.nio.file.Path

class SessionServedRowTest {
    @TempDir lateinit var root: Path

    private val rig by lazy { TeamRig(root) }
    private var reading = false

    /** Every conversation's newest reply came from another model than the one splice served. */
    private val conversation = object : CardTranscripts() {
        override fun tail(sessionId: String, roots: List<Path>, cwd: String?) = SessionTail("claude-fable-5-1", null)
    }
    private val routes by lazy {
        SessionsRoutes(
            rig.registry,
            conversation,
            settings = TranscriptViewSettings { reading },
            facts = SessionRowFacts(servedOf = SessionServedOf { id -> "claude-opus-5-5".takeIf { id == LEAD } }),
        )
    }

    @Test
    fun `with reading off a session reads no model from its conversation and names the one splice served it`() {
        val rows = SessionRows.of(routes)
        val lead = rows.getValue(LEAD)

        assertEquals(JsonNull, lead.getValue("model"), "reading off reads nothing from the conversation")
        assertEquals("claude-opus-5-5", lead.getValue("served_model").jsonPrimitive.content)
        assertFalse(rows.getValue(BUILDER).containsKey("served_model"), "a session splice never served names none")

        reading = true
        val read = SessionRows.of(routes).getValue(LEAD)
        assertEquals("claude-fable-5-1", read.getValue("model").jsonPrimitive.content, "reading on, it is there")
    }

    @Test
    fun `the listing says reading is off, so the console shows no question a session waits on`() {
        val listing = Json.parseToJsonElement(routes.sessionsJson()).jsonObject

        assertEquals(false, listing.getValue("reading").jsonPrimitive.boolean)
    }

    @Test
    fun `Continue on keeps the served model as the one a move left`() {
        val lead = rig.registry.read().first { it.sessionId == LEAD }

        assertEquals("claude-opus-5-5", routes.modelOf(lead))
    }
}
