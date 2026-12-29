// NEW: Dec 29, 2026 — the console's answer over HTTP on a menu drawn without numbers that has more options than the
// nine a page can name, while the client points at one past them. The option the person chose is the one accepted.
package splice.sessions.prompt

import io.ktor.client.request.post
import io.ktor.client.request.setBody
import io.ktor.client.statement.bodyAsText
import io.ktor.http.HttpStatusCode
import io.ktor.server.request.receiveText
import io.ktor.server.routing.post
import io.ktor.server.routing.routing
import io.ktor.server.testing.testApplication
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Test
import splice.core.session.SessionKey
import splice.core.session.SessionPane
import splice.sessions.http.FakePanes
import splice.sessions.http.FakeTerminal
import splice.sessions.http.SessionDrive
import splice.sessions.http.teams.SessionDriver
import splice.sessions.http.teams.TerminalSource

private const val SESSION = "f6f6f6f6-0000-4000-8000-000000000006"

class LongPointerMenuAnswerTest {
    private val terminal = FakeTerminal()
    private val panes = FakePanes().apply { remember(SESSION, SessionPane("%8")) }
    private val drive = SessionDrive(TerminalSource { SessionDriver(terminal, panes) })

    @Test
    fun `an answer moves up from the tenth option the client points at to the one the person chose`() =
        testApplication {
            application {
                routing {
                    post("/api/sessions/{id}/answer") {
                        drive.answerJson(call.parameters["id"].orEmpty(), call.receiveText()).send(call)
                    }
                }
            }
            val above = (1..9).joinToString("\n") { "   Folder $it" }
            terminal.screenText = " Which folder?\n\n$above\n ❯ Folder 10\n"

            val reply = client.post("/api/sessions/$SESSION/answer") {
                setBody("""{"choice": 7, "label": "Folder 7"}""")
            }

            assertEquals(HttpStatusCode.OK, reply.status, reply.bodyAsText())
            assertEquals(List(3) { SessionKey.PREVIOUS } + SessionKey.ACCEPT, terminal.pressed.map { it.second })
        }
}
