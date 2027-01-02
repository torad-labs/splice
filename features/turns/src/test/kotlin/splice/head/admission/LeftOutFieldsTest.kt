// NEW: a turn whose request carries a field splice does not know runs without it and says so, where it used to be
// refused. Real heads in front of the scripted provider, read as Claude Code reads them.
package splice.head.admission

import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonObjectBuilder
import kotlinx.serialization.json.addJsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonArray
import kotlinx.serialization.json.putJsonObject
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import splice.core.budget.BudgetBlock
import splice.core.budget.HeadBudget
import splice.core.budget.NoHeadBudget
import splice.core.client.AGENT_HEADER
import splice.core.client.REQUEST_CLASS_AUXILIARY
import splice.core.client.REQUEST_CLASS_HEADER
import splice.core.turn.SpliceNotice
import splice.head.scripted.ClientAnswer
import splice.head.scripted.ClientRequest
import splice.head.scripted.HeadShape
import splice.head.scripted.reply
import splice.head.scripted.withScriptedHeads
import java.nio.file.Path
import java.time.Instant

private const val FIELD = "sampling_seed"
private const val SESSION = "left-out-session"
private const val SAID = "went to scripted-responses without `$FIELD`"

class LeftOutFieldsTest {
    /** A session's own turn: it carries a tool, as every one Claude Code sends does. */
    private fun turn(
        stream: Boolean = true,
        headers: Map<String, String> = emptyMap(),
        fields: JsonObjectBuilder.() -> Unit = { put(FIELD, 7) },
    ) = ClientRequest(
        stream = stream,
        session = SESSION,
        headers = headers,
        extra = buildJsonObject {
            putJsonArray("tools") {
                addJsonObject {
                    put("name", "lookup")
                    putJsonObject("input_schema") { put("type", "object") }
                }
            }
            fields()
        },
    )

    /** A request of Claude Code's with no tools, carrying the unknown field: a side request or a conversation with
     *  every tool disabled, which its [headers] or its [system] instruction say, or nothing does. */
    private fun sideRequest(
        headers: Map<String, String> = emptyMap(),
        system: String? = null,
        session: String = SESSION,
    ) = ClientRequest(
        session = session,
        headers = headers,
        extra = buildJsonObject {
            put(FIELD, 7)
            system?.let { put("system", it) }
        },
    )

    private fun ClientAnswer.saysLeftOut(): Boolean = notices.any { SAID in it }

    @Test
    fun `an unknown field is left out, and the provider reads the bytes it reads without it`(@TempDir tmp: Path) =
        runTest {
            withScriptedHeads(tmp) {
                provider.script(reply { responsesAnswer("answered") })
                val head = responses()

                head.client.send(turn { })
                val answer = head.client.send(turn())

                assertEquals("answered", answer.text, answer.describe())
                val (plain, without) = provider.requests.map { it.body }
                assertEquals(plain, without)
            }
        }

    @Test
    fun `turned off for one provider, the turn is refused there and runs on another`(@TempDir tmp: Path) = runTest {
        withScriptedHeads(tmp) {
            provider.script(reply { responsesAnswer("answered") })
            val refusing = responses(HeadShape(leavesOutUnknown = false))
            val running = responses()

            val refused = refusing.client.send(turn())

            assertEquals(400, refused.status, refused.describe())
            assertEquals("false", refused.shouldRetry)
            val said = refused.error?.message.orEmpty()
            assertTrue("`$FIELD`" in said && "leaveOutUnknownFields" in said, said)
            assertTrue(provider.requests.isEmpty(), "a refused turn reached the provider")
            assertEquals("answered", running.client.send(turn()).text)
            // The setting refuses only what splice does not know.
            assertEquals("answered", refusing.client.send(turn { put("diagnostics", JsonObject(emptyMap())) }).text)
        }
    }

    @Test
    fun `an unknown value of a hint runs, and a control splice knows is refused with the setting on or off`(
        @TempDir tmp: Path,
    ) = runTest {
        withScriptedHeads(tmp) {
            provider.script(reply { responsesAnswer("answered") })
            for (leavesOut in listOf(true, false)) {
                val refused = responses(HeadShape(leavesOutUnknown = leavesOut)).client.send(turn { put("top_k", 40) })

                assertEquals(400, refused.status, refused.describe())
                assertTrue("top_k sampling" in refused.error?.message.orEmpty(), refused.describe())
            }
            assertTrue(provider.requests.isEmpty())

            val answer = responses().client.send(turn { putJsonObject("reasoning") { put("context", "session") } })

            assertEquals("answered", answer.text, answer.describe())
            assertTrue("`reasoning.context`" in answer.notices.single(), "${answer.notices}")
        }
    }

    @Test
    fun `a session reads the line once, before its answer`(@TempDir tmp: Path) = runTest {
        withScriptedHeads(tmp) {
            provider.script(reply { responsesAnswer("answered") })
            val head = responses()

            val first = head.client.send(turn())
            val second = head.client.send(turn())
            val another = head.client.send(turn { put("other_field", true) })

            assertTrue(SAID in first.notices.single(), first.describe())
            val opened = first.events.filter { it.name == "content_block_start" }.map { it.data }
            assertTrue("thinking" in opened.first() && "\"text\"" in opened.last(), "$opened")
            assertEquals("answered", first.text)
            assertTrue(second.notices.isEmpty(), "${second.notices}")
            assertTrue("`other_field`" in another.notices.single(), "a field of its own is said: ${another.notices}")
        }
    }

    @Test
    fun `turns the person does not read carry no line and leave it for the one they do`(@TempDir tmp: Path) = runTest {
        withScriptedHeads(tmp) {
            provider.script(reply { responsesAnswer("answered") })
            val head = responses()
            val compaction = "Your task is to create a detailed summary of this conversation."

            val side = head.client.send(sideRequest(mapOf(REQUEST_CLASS_HEADER to REQUEST_CLASS_AUXILIARY)))
            val subagent = head.client.send(turn(headers = mapOf(AGENT_HEADER to "agent-1")))
            val whole = head.client.send(turn(stream = false))
            val compacted = head.client.send(
                turn {
                    put(FIELD, 7)
                    put("system", compaction)
                },
            )

            listOf(side, subagent, whole, compacted).forEach { answer ->
                assertEquals(200, answer.status, answer.describe())
                assertTrue(answer.notices.isEmpty() && FIELD !in answer.body, answer.describe())
            }
            assertTrue(head.client.send(turn()).saysLeftOut())
        }
    }

    // Heads removal, gap 5. A head's listener read every request of Claude Code's with no tools as a side request, and
    // the gateway only a title's or a tool summary's. Neither held against Claude Code 2.1.330 on its own wire: a
    // prompt hook's check carries no tools and neither instruction, and a conversation started with every tool
    // disabled carries no tools at all. The client says which a request is (its request class, one of the gateway
    // hint headers a splice launch turns on), and the gateway takes its word.
    @Test
    fun `a request with no tools is a side request when Claude Code says so or its instruction does`(
        @TempDir tmp: Path,
    ) = runTest {
        withScriptedHeads(tmp) {
            provider.script(reply { responsesAnswer("answered") })
            val head = responses()
            val hook = "You are evaluating a hook in Claude Code. The user's text says what to check."
            val title = "Generate a concise, sentence-case title (3-7 words) for this coding session."

            val sides = listOf(
                sideRequest(mapOf(REQUEST_CLASS_HEADER to REQUEST_CLASS_AUXILIARY)),
                sideRequest(system = hook),
                sideRequest(system = title),
            ).map { head.client.send(it) }

            sides.forEach { answer ->
                assertEquals(200, answer.status, answer.describe())
                assertTrue(answer.notices.isEmpty(), answer.describe())
            }
            assertTrue(head.client.send(turn()).saysLeftOut(), "the line waits for a turn the person reads")
        }
    }

    @Test
    fun `a conversation with every tool disabled reads the line`(@TempDir tmp: Path) = runTest {
        withScriptedHeads(tmp) {
            provider.script(reply { responsesAnswer("answered") })
            val head = responses()

            // What `claude --tools ""` sends: no tools, and with the hint headers on, its own word that it is main.
            val said = head.client.send(sideRequest(mapOf(REQUEST_CLASS_HEADER to "main"), session = "said-main"))
            val unsaid = head.client.send(sideRequest(session = "said-nothing"))
            // Claude Code's word outranks an instruction that reads like a side request's.
            val worded = head.client.send(
                sideRequest(
                    mapOf(REQUEST_CLASS_HEADER to "main"),
                    system = "Generate a short title for this conversation.",
                    session = "worded",
                ),
            )

            listOf(said, unsaid, worded).forEach { assertTrue(it.saysLeftOut(), it.describe()) }
        }
    }

    @Test
    fun `an overflow before the answer keeps its 400 and the session's next turn reads the line`(@TempDir tmp: Path) =
        runTest {
            withScriptedHeads(tmp) {
                provider.script(
                    reply {
                        status(400)
                        openAiErrorBody("invalid_request_error", "This is too long.", "context_length_exceeded")
                    },
                    reply { responsesAnswer("answered") },
                )
                val head = responses()

                val overflow = head.client.send(turn())
                val next = head.client.send(turn())

                assertEquals(400, overflow.status, overflow.describe())
                assertFalse(FIELD in overflow.body, overflow.body)
                assertTrue(next.saysLeftOut(), next.describe())
            }
        }

    @Test
    fun `a transcript that holds the line sends nothing of it upstream`(@TempDir tmp: Path) = runTest {
        withScriptedHeads(tmp) {
            provider.script(reply { responsesAnswer("answered") })
            val head = responses()
            val line = head.client.send(turn()).notices.single()

            val replayed = head.client.send(
                turn {
                    putJsonArray("messages") {
                        addJsonObject {
                            put("role", "user")
                            put("content", "Say something.")
                        }
                        addJsonObject {
                            put("role", "assistant")
                            putJsonArray("content") {
                                addJsonObject {
                                    put("type", "thinking")
                                    put("thinking", line)
                                    put("signature", SpliceNotice.SIGNATURE)
                                }
                                addJsonObject {
                                    put("type", "text")
                                    put("text", "answered")
                                }
                            }
                        }
                        addJsonObject {
                            put("role", "user")
                            put("content", "And again.")
                        }
                    }
                },
            )

            assertEquals("answered", replayed.text, replayed.describe())
            val sent = provider.requests.last().body
            assertTrue("And again." in sent, sent)
            assertFalse(FIELD in sent || SpliceNotice.SIGNATURE in sent, sent)
        }
    }

    @Test
    fun `a chat provider leaves the field out and says so, and a passthrough forwards it and says nothing`(
        @TempDir tmp: Path,
    ) = runTest {
        withScriptedHeads(tmp) {
            provider.script(reply { chatAnswer("answered") })
            val chat = chat().client.send(turn())
            provider.script(reply { anthropicAnswer("answered") })
            val passthrough = anthropic(HeadShape(leavesOutUnknown = false)).client.send(turn())

            assertEquals(listOf("answered", "answered"), listOf(chat.text, passthrough.text))
            assertTrue("`$FIELD`" in chat.notices.single(), chat.describe())
            assertTrue(passthrough.notices.isEmpty(), passthrough.describe())
            val (toChat, toAnthropic) = provider.requests.map { it.body }
            assertFalse(FIELD in toChat, toChat)
            assertTrue(FIELD in toAnthropic, toAnthropic)
        }
    }

    @Test
    fun `a turn that is sent is logged once per field, and one refused for its budget is not`(@TempDir tmp: Path) =
        runTest {
            withScriptedHeads(tmp) {
                provider.script(reply { chatAnswer("answered") })
                val spent = budgetedChat(Spent)
                val open = budgetedChat(NoHeadBudget)

                assertEquals(400, spent.client.send(turn()).status)
                repeat(2) { assertEquals("answered", open.client.send(turn()).text) }

                fun said(log: List<String>) = log.count { "sends turns without `$FIELD`" in it }
                assertEquals(0, said(spent.log), "${spent.log}")
                assertEquals(1, said(open.log), "${open.log}")
            }
        }

    private object Spent : HeadBudget {
        override fun admit() = BudgetBlock("spent", "spent", "$1", Instant.EPOCH)

        override fun spent(atMs: Long, model: String, counters: Map<String, Long>) = Unit
    }
}
