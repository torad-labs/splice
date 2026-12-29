// NEW: Dec 29, 2026 — the answer route given a number no key names. 4294967297 is 1 once cut to 32 bits, and Yes is
// the first option: a choice outside 1 to 9 is refused in words, and nothing is pressed.
package splice.sessions.http

import io.ktor.client.request.post
import io.ktor.client.request.setBody
import io.ktor.client.statement.bodyAsText
import io.ktor.http.HttpStatusCode
import io.ktor.server.request.receiveText
import io.ktor.server.routing.post
import io.ktor.server.routing.routing
import io.ktor.server.testing.ApplicationTestBuilder
import io.ktor.server.testing.testApplication
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import splice.core.session.SessionKey
import splice.core.session.SessionPane
import splice.sessions.http.teams.SessionDriver
import splice.sessions.http.teams.TerminalSource

class AnswerChoiceRangeTest {
    private val pane = SessionPane("%lead")
    private val terminal = FakeTerminal(screenText = " Do you want to proceed?\n ❯ 1. Yes\n   2. No\n")
    private val panes = FakePanes().apply { remember(LEAD, pane) }
    private val drive = SessionDrive(TerminalSource { SessionDriver(terminal, panes) })

    /** The route as the control server mounts it: the id from the path, the body as it was posted. */
    private fun ApplicationTestBuilder.serve() = application {
        routing {
            post("/api/sessions/{id}/answer") {
                drive.answerJson(call.parameters["id"].orEmpty(), call.receiveText()).send(call)
            }
        }
    }

    @Test
    fun `a choice past 32 bits is refused, never taken for the option its low bits name`() = testApplication {
        serve()

        for (choice in listOf(4_294_967_297L, 4_294_967_298L, -4_294_967_295L)) {
            val reply = client.post("/api/sessions/$LEAD/answer") { setBody("""{"choice": $choice}""") }

            assertEquals(HttpStatusCode.BadRequest, reply.status, "$choice: ${reply.bodyAsText()}")
            assertTrue(reply.bodyAsText().contains("1 to 9"), reply.bodyAsText())
        }
        assertTrue(terminal.pressed.isEmpty(), "nothing is pressed: ${terminal.pressed}")

        val answered = client.post("/api/sessions/$LEAD/answer") { setBody("""{"choice": 2}""") }
        assertEquals(HttpStatusCode.OK, answered.status, answered.bodyAsText())
        assertEquals(listOf(pane to SessionKey.CHOICE_2), terminal.pressed)
    }
}
