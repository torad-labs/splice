// NEW: Dec 29, 2026 — the console's screen read and answer over HTTP, on a screen that still shows a numbered list
// above the menu the client is waiting on. The menu lowest on the screen is the one offered and answered.
package splice.sessions.prompt

import io.ktor.client.request.get
import io.ktor.client.request.post
import io.ktor.client.request.setBody
import io.ktor.client.statement.bodyAsText
import io.ktor.http.HttpStatusCode
import io.ktor.server.request.receiveText
import io.ktor.server.routing.get
import io.ktor.server.routing.post
import io.ktor.server.routing.routing
import io.ktor.server.testing.ApplicationTestBuilder
import io.ktor.server.testing.testApplication
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Test
import splice.core.session.SessionKey
import splice.core.session.SessionPane
import splice.sessions.http.FakePanes
import splice.sessions.http.FakeTerminal
import splice.sessions.http.SessionDrive
import splice.sessions.http.teams.SessionDriver
import splice.sessions.http.teams.TerminalSource

private const val SESSION = "e5e5e5e5-0000-4000-8000-000000000005"

class LatestMenuAnswerTest {
    private val terminal = FakeTerminal()
    private val panes = FakePanes().apply { remember(SESSION, SessionPane("%7")) }
    private val drive = SessionDrive(TerminalSource { SessionDriver(terminal, panes) })

    /** The two routes as the control server mounts them. */
    private fun ApplicationTestBuilder.serve() = application {
        routing {
            get("/api/sessions/{id}/screen") { drive.screen(call.parameters["id"].orEmpty()).send(call) }
            post("/api/sessions/{id}/answer") {
                drive.answerJson(call.parameters["id"].orEmpty(), call.receiveText()).send(call)
            }
        }
    }

    private suspend fun ApplicationTestBuilder.offered(): List<String> {
        val body = client.get("/api/sessions/$SESSION/screen").bodyAsText()
        return Json.parseToJsonElement(body).jsonObject.getValue("choices").jsonArray
            .map { it.jsonObject.getValue("label").jsonPrimitive.content }
    }

    private suspend fun ApplicationTestBuilder.answer(choice: Int, label: String) {
        val reply = client.post("/api/sessions/$SESSION/answer") {
            setBody("""{"choice": $choice, "label": "$label"}""")
        }
        assertEquals(HttpStatusCode.OK, reply.status, reply.bodyAsText())
    }

    @Test
    fun `a menu without numbers under an older numbered list is the one offered, and is answered by pointing`() =
        testApplication {
            serve()
            terminal.screenText = "⏺ Two ways to go:\n\n  1. Fix the parser\n  2. Add a test\n\n$trustScreen\n"

            assertEquals(listOf("No, exit", "Yes, I trust this folder"), offered())
            answer(2, "Yes, I trust this folder")
            assertEquals(listOf(SessionKey.NEXT, SessionKey.ACCEPT), terminal.pressed.map { it.second })
        }

    @Test
    fun `a numbered menu pointing at its tenth option still answers its first nine by their digits`() =
        testApplication {
            serve()
            val nine = (1..9).joinToString("\n") { "   $it. option $it\n      what option $it does" }
            terminal.screenText = " Which one?\n$nine\n ❯ 10. option 10\n"

            assertEquals((1..9).map { "option $it" }, offered())
            answer(3, "option 3")
            assertEquals(listOf(SessionKey.CHOICE_3), terminal.pressed.map { it.second })
        }
}
