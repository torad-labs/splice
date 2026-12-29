// NEW: V4-130 — which SendMessage calls a head reports to the console, and which requests it counts as a near miss of
// the activity side query. HeadEventsTest drives the usual shapes; these are the ones a live head sees too rarely to
// leave to it: an old call further back in the history, a call with no usable `to`, a request with no session header,
// and the near-miss boundary. Each is a request a client sends to a running head.
package splice.head

import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonObject
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import splice.core.session.HeadEvents
import splice.core.session.NoHeadEvents
import splice.head.scripted.ClientRequest
import java.nio.file.Path
import java.util.concurrent.CopyOnWriteArrayList

/** The activity side query Claude Code sends, which the head answers itself. */
private const val SIDE_QUERY = "Describe your most recent action in 3-5 words using present tense (-ing)."

private const val NO_SESSION_HEADER = ""

private class ConsoleFacts : HeadEvents by NoHeadEvents {
    val sent = CopyOnWriteArrayList<String>()
    val nearMisses = CopyOnWriteArrayList<String?>()

    override fun messageSent(session: String, to: String, toolUseId: String) {
        sent += "$session $to $toolUseId"
    }

    override fun labelQueryUpstream(session: String?) {
        nearMisses += session
    }
}

class MessageEdgesTest {
    private val facts = ConsoleFacts()

    private fun head(tmp: Path) =
        headDeps(tmp, seams = HeadDeps.HeadSeams(reports = HeadDeps.HeadReports(events = facts)))

    private fun request(session: String, vararg messages: String) = ClientRequest(
        session = session,
        extra = Json.parseToJsonElement("""{"messages":[${messages.joinToString(",")}]}""").jsonObject,
    )

    private fun send(id: String, input: String) =
        """{"type":"tool_use","id":"$id","name":"SendMessage","input":$input}"""

    private fun assistant(vararg blocks: String) = """{"role":"assistant","content":[${blocks.joinToString(",")}]}"""

    private fun results(vararg ids: String) = ids.joinToString(",", """{"role":"user","content":[""", "]}") {
        """{"type":"tool_result","tool_use_id":"$it","content":"done"}"""
    }

    private fun user(text: String = "go") = """{"role":"user","content":"$text"}"""

    @Test
    fun `only the last assistant message is read, and only calls with a usable to`(@TempDir tmp: Path) = runBlocking {
        withBookedHead(head(tmp)) {
            turn(
                request(
                    "s-1",
                    user(),
                    assistant(send("toolu_old", """{"to":"old-peer"}""")),
                    results("toolu_old"),
                    assistant(
                        send("toolu_1", """{"to":"uds:/run/a.sock","message":"hi"}"""),
                        send("toolu_2", """{"to":"  "}"""),
                        send("toolu_3", """{"to":7}"""),
                        """{"type":"tool_use","id":"toolu_4","name":"Read","input":{"to":"not-a-send"}}""",
                    ),
                    results("toolu_1", "toolu_2", "toolu_3", "toolu_4"),
                ),
            )
        }

        assertEquals(listOf("s-1 uds:/run/a.sock toolu_1"), facts.sent)
    }

    @Test
    fun `a request without a session header reports nothing, and a later one with it still can`(@TempDir tmp: Path) =
        runBlocking {
            val carrying = arrayOf(user(), assistant(send("toolu_1", """{"to":"peer"}""")), results("toolu_1"))

            withBookedHead(head(tmp)) {
                turn(request(NO_SESSION_HEADER, *carrying))
                assertEquals(emptyList<String>(), facts.sent, "an edge needs a sender")
                turn(request("s-1", *carrying))
                turn(request("s-1", *carrying))
            }

            assertEquals(listOf("s-1 peer toolu_1"), facts.sent, "the first sight WITH a sender is the one reported")
        }

    @Test
    fun `a reworded side query is a near miss, and neither the exact query nor ordinary text is`(@TempDir tmp: Path) =
        runBlocking {
            withBookedHead(head(tmp)) {
                turn(request("reworded", user("Summarize your MOST RECENT ACTION in Present Tense.")))
                turn(request("one-phrase", user("what was your most recent action?")))
                turn(request("ordinary", user("fix the bug")))
                turn(request("exact", user(SIDE_QUERY)))
                assertEquals(3, provider.requests.size, "the head answers the exact query itself")
            }

            assertEquals(listOf("reworded"), facts.nearMisses)
        }
}
