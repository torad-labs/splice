package splice.provider.antigravity.door

import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.joinAll
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonArray
import kotlinx.serialization.json.putJsonObject
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import splice.core.util.LogSink
import splice.core.util.WallClock
import java.nio.file.Files
import java.nio.file.Path
import java.util.concurrent.atomic.AtomicLong

class DoorAgyRecoveryAndStopReasonTest {
    @TempDir
    lateinit var tempDir: Path

    @Test
    fun `fresh prompt after restart or eviction preserves trailing tool_results and interleaved text in order`() =
        runBlocking {
            val promptLog = tempDir.resolve("prompts.jsonl")
            val script = writeFakeAgy(recordingAgyScript(promptLog, "end_turn"))
            AntigravityDoorEngine(this, Dispatchers.IO, LogSink {}, agy = listOf(script.toString())).use { engine ->
                val resultOnly = toolFollowUpRequest(
                    system = "Be concise.",
                    blocks = listOf(
                        buildJsonObject {
                            put("type", "tool_result")
                            put("tool_use_id", "toolu_1")
                            put("content", "$142.50")
                        },
                    ),
                )
                val res1 = engine.serve(resultOnly, "gem-4-neon", NoopSink)
                assertEquals(DoorAgyTurnResult.Completed(false, false, 10, 5), res1)

                val mixed = toolFollowUpRequest(
                    system = "Be concise.",
                    blocks = listOf(
                        buildJsonObject {
                            put("type", "tool_result")
                            put("tool_use_id", "toolu_2")
                            put("is_error", true)
                            put("content", "quota exceeded")
                        },
                        buildJsonObject {
                            put("type", "text")
                            put("text", "Retry with fallback source")
                        },
                    ),
                    firstUser = "check AMD price",
                )
                val res2 = engine.serve(mixed, "gem-4-neon", NoopSink)
                assertEquals(DoorAgyTurnResult.Completed(false, false, 10, 5), res2)
            }

            val prompts = Files.readAllLines(promptLog).map { promptTexts(it) }
            assertEquals(2, prompts.size)
            assertTrue(
                prompts[0][0].contains("Be concise.") && prompts[0][0].contains("[Tool lookup_price:"),
                "${prompts[0]}",
            )
            assertEquals("[Tool result for lookup_price (toolu_1): $142.50]", prompts[0][1])

            assertTrue(prompts[1][0].contains("User: check AMD price"), "${prompts[1]}")
            assertEquals("[Tool error (toolu_2): quota exceeded]", prompts[1][1])
            assertEquals("Retry with fallback source", prompts[1][2])
        }

    @Test
    fun `idle session eviction before tool_result follow-up re-seeds fresh session with trailing tool_result`() =
        runBlocking {
            val promptLog = tempDir.resolve("evicted-prompts.jsonl")
            val script = writeFakeAgy(recordingAgyScript(promptLog, "end_turn"))
            val now = AtomicLong(1_000L)
            val engine = AntigravityDoorEngine(
                scope = this,
                io = Dispatchers.IO,
                log = LogSink {},
                agy = listOf(script.toString()),
                idleTtlMs = 500L,
                clock = WallClock { now.get() },
            )
            engine.use {
                val first = buildJsonObject {
                    put("model", "gem-4-neon")
                    putJsonArray("messages") {
                        add(buildJsonObject { put("role", "user"); put("content", "what is NVDA price?") })
                    }
                }
                assertEquals(DoorAgyTurnResult.Completed(false, false, 10, 5), it.serve(first, "gem-4-neon", NoopSink))

                now.addAndGet(5_000L)
                val followUp = toolFollowUpRequest(
                    system = null,
                    blocks = listOf(
                        buildJsonObject {
                            put("type", "tool_result")
                            put("tool_use_id", "toolu_9")
                            put("content", "$148.00")
                        },
                    ),
                )
                val res = it.serve(followUp, "gem-4-neon", NoopSink)
                assertEquals(DoorAgyTurnResult.Completed(false, false, 10, 5), res)
            }

            val secondPrompt = promptTexts(Files.readAllLines(promptLog).last())
            assertTrue(secondPrompt.any { "[Tool result (toolu_9): $148.00]" in it }, "$secondPrompt")
            assertTrue(secondPrompt.first().contains("Conversation so far:"), "$secondPrompt")
        }

    @Test
    fun `a chat goes on in its own agy session only while the request matches what that session heard`() = runBlocking {
        val promptLog = tempDir.resolve("chats.jsonl")
        val script = writeFakeAgy(recordingAgyScript(promptLog, "end_turn"))
        AntigravityDoorEngine(this, Dispatchers.IO, LogSink {}, agy = listOf(script.toString())).use { engine ->
            suspend fun ask(vararg said: String): List<String> {
                engine.serve(chat(said.toList()), "gem-4-neon", NoopSink)
                return promptTexts(Files.readAllLines(promptLog).last())
            }
            // The scripted agy answers every prompt with "partial".
            assertEquals(listOf("hi"), ask("hi"))
            assertEquals(listOf("about ALPHA"), ask("hi", "partial", "about ALPHA"), "the same chat needs no replay")

            // Another chat opens with the same words, and the first is taken up again.
            assertEquals(listOf("hi"), ask("hi"))
            val back = ask("hi", "partial", "about ALPHA", "partial", "and then?")
            assertTrue("about ALPHA" in back.first() && back.last() == "and then?", "$back")

            // The same words, but an answer this agy never gave: another chat, or a turn another model answered.
            assertEquals(listOf("hi"), ask("hi"))
            val foreign = ask("hi", "BETA answered", "and then?")
            assertTrue("BETA answered" in foreign.first() && foreign.last() == "and then?", "$foreign")
        }
    }

    @Test
    fun `a chat whose agy ended between turns goes on in a fresh one, history included`() = runBlocking {
        val promptLog = tempDir.resolve("ended.jsonl")
        val script = writeFakeAgy(recordingAgyScript(promptLog, "end_turn", afterTurn = "exit 0"))
        val agyOutputs = Job()
        val scope = CoroutineScope(agyOutputs)
        AntigravityDoorEngine(scope, Dispatchers.IO, LogSink {}, agy = listOf(script.toString())).use { engine ->
            val answered = DoorAgyTurnResult.Completed(false, false, 10, 5)
            assertEquals(answered, engine.serve(chat(listOf("hi")), "gem-4-neon", NoopSink))
            // The one thing running in the scope reads agy's output, and it finishes once agy has ended.
            agyOutputs.children.toList().joinAll()

            val followUp = chat(listOf("hi", "partial", "and then?"))
            assertEquals(answered, engine.serve(followUp, "gem-4-neon", NoopSink))
        }
        val second = promptTexts(Files.readAllLines(promptLog).last())
        assertTrue("partial" in second.first() && second.last() == "and then?", "$second")
    }

    /** A chat of [said], the person and the assistant by turns, the last message carrying a cache mark. */
    private fun chat(said: List<String>): JsonObject = buildJsonObject {
        put("model", "gem-4-neon")
        putJsonArray("messages") {
            said.forEachIndexed { at, text ->
                add(
                    buildJsonObject {
                        put("role", if (at % 2 == 0) "user" else "assistant")
                        putJsonArray("content") {
                            add(
                                buildJsonObject {
                                    put("type", "text")
                                    put("text", text)
                                    if (at == said.lastIndex) {
                                        putJsonObject("cache_control") { put("type", "ephemeral") }
                                    }
                                },
                            )
                        }
                    },
                )
            }
        }
    }

    @Test
    fun `stopReason classification honors L3 across clean, truncated, interrupted, refused, missing, and unknown`() =
        runBlocking {
            assertEquals(
                DoorAgyTurnResult.Completed(hasToolUse = false, incomplete = false, inputTokens = 10, outputTokens = 5),
                runWithStopReason("end_turn"),
            )
            assertEquals(
                DoorAgyTurnResult.Completed(hasToolUse = false, incomplete = true, inputTokens = 10, outputTokens = 5),
                runWithStopReason("max_tokens"),
            )

            val cases = listOf(
                "cancelled" to "cancelled",
                "refusal" to "refused",
                "max_turn_requests" to "max_turn_requests",
                "interrupted" to "interrupted",
                null to "without stopReason",
            )
            for ((stopReason, expectedFragment) in cases) {
                val outcome = runWithStopReason(stopReason)
                assertTrue(
                    outcome is DoorAgyTurnResult.Failed && expectedFragment in outcome.message,
                    "stopReason=$stopReason must fail honestly mentioning '$expectedFragment', got $outcome",
                )
            }
        }

    @Test
    fun `non-clean stopReason marks session dead so next turn starts a fresh session`() = runBlocking {
        val countFile = tempDir.resolve("session-starts.log")
        val script = writeFakeAgy(failThenSucceedAgyScript(countFile))
        AntigravityDoorEngine(this, Dispatchers.IO, LogSink {}, agy = listOf(script.toString())).use { engine ->
            val req = buildJsonObject {
                put("model", "gem-4-neon")
                putJsonArray("messages") {
                    add(buildJsonObject { put("role", "user"); put("content", "hello") })
                }
            }
            val first = engine.serve(req, "gem-4-neon", NoopSink)
            assertTrue(first is DoorAgyTurnResult.Failed, "cancelled turn must fail: $first")

            val second = engine.serve(req, "gem-4-neon", NoopSink)
            assertEquals(DoorAgyTurnResult.Completed(false, false, 10, 5), second)
            assertEquals(2, Files.readAllLines(countFile).size, "second turn must open a fresh session")
        }
    }

    @Test
    fun `a chat whose reply came out broken goes on by itself and needs no replay after`() = runBlocking {
        val promptLog = tempDir.resolve("broken.jsonl")
        val script = writeFakeAgy(brokenRepliesAgyScript(promptLog, BROKEN_REPLY, failures = 2))
        AntigravityDoorEngine(this, Dispatchers.IO, LogSink {}, agy = listOf(script.toString())).use { engine ->
            val answered = DoorAgyTurnResult.Completed(false, false, 10, 5)
            assertEquals(answered, engine.serve(chat(listOf("hi")), "gem-4-neon", NoopSink))
            assertEquals(answered, engine.serve(chat(listOf("hi", "partial", "and then?")), "gem-4-neon", NoopSink))
        }
        val prompts = Files.readAllLines(promptLog).map { promptTexts(it).single() }
        assertEquals(listOf("hi", "and then?"), listOf(prompts.first(), prompts.last()))
        assertEquals(4, prompts.size, "$prompts")
        assertTrue(prompts.slice(1..2).all { it.startsWith("Continue the interrupted turn") }, "$prompts")
    }

    @Test
    fun `a reply that stays broken ends the chat turn with agy's words, and a blocked one is not asked for again`() =
        runBlocking {
            for ((words, asked) in listOf(BROKEN_REPLY to 4, BLOCKED_REPLY to 1)) {
                val promptLog = tempDir.resolve("given-up-$asked.jsonl")
                val script = writeFakeAgy(brokenRepliesAgyScript(promptLog, words, failures = 9))
                AntigravityDoorEngine(this, Dispatchers.IO, LogSink {}, agy = listOf(script.toString())).use { engine ->
                    val outcome = engine.serve(chat(listOf("hi")), "gem-4-neon", NoopSink)
                    assertEquals(DoorAgyTurnResult.Failed(words), outcome)
                }
                assertEquals(asked, Files.readAllLines(promptLog).size, words)
            }
        }

    /** An agy that gives its first [failures] prompts up in [words], and answers the others with "partial". */
    private fun brokenRepliesAgyScript(promptLog: Path, words: String, failures: Int): String {
        val answered = "id=${'$'}(echo \"${'$'}line\" | sed -n 's/.*\"id\":\\([0-9]*\\).*/\\1/p')\n"
        val refusal = """
            if [[ ${'$'}(wc -l < "$promptLog") -le $failures ]]; then
              echo "{\"jsonrpc\":\"2.0\",\"id\":${'$'}id,\"error\":{\"code\":-32603,\"message\":\"$words\"}}"
              continue
            fi
        """.trimIndent()
        val script = recordingAgyScript(promptLog, "end_turn").trim()
        val logged = "echo \"${'$'}line\" >> \"$promptLog\"\n"
        return script.replace(logged, logged + answered + refusal + "\n")
    }

    private suspend fun runWithStopReason(stopReason: String?): DoorAgyTurnResult {
        val promptLog = tempDir.resolve("stop-${stopReason ?: "missing"}-${System.nanoTime()}.jsonl")
        val script = writeFakeAgy(recordingAgyScript(promptLog, stopReason))
        return kotlinx.coroutines.coroutineScope {
            AntigravityDoorEngine(this, Dispatchers.IO, LogSink {}, agy = listOf(script.toString())).use { engine ->
                val req = buildJsonObject {
                    put("model", "gem-4-neon")
                    putJsonArray("messages") {
                        add(buildJsonObject { put("role", "user"); put("content", "ping") })
                    }
                }
                engine.serve(req, "gem-4-neon", NoopSink)
            }
        }
    }

    private fun promptTexts(line: String): List<String> =
        Json.parseToJsonElement(line).jsonObject
            .getValue("params").jsonObject
            .getValue("prompt").jsonArray
            .map { it.jsonObject.getValue("text").jsonPrimitive.content }

    private fun toolFollowUpRequest(
        system: String?,
        blocks: List<JsonObject>,
        firstUser: String = "what is NVDA price?",
    ): JsonObject = buildJsonObject {
        put("model", "gem-4-neon")
        if (system != null) put("system", system)
        putJsonArray("messages") {
            add(buildJsonObject { put("role", "user"); put("content", firstUser) })
            add(
                buildJsonObject {
                    put("role", "assistant")
                    putJsonArray("content") {
                        add(
                            buildJsonObject {
                                put("type", "tool_use")
                                put("id", "toolu_1")
                                put("name", "lookup_price")
                                putJsonObject("input") { put("symbol", "NVDA") }
                            },
                        )
                    }
                },
            )
            add(
                buildJsonObject {
                    put("role", "user")
                    putJsonArray("content") { blocks.forEach(::add) }
                },
            )
        }
    }

    /** An agy that logs each prompt, answers it with "partial" and [stopReason], then runs [afterTurn]. */
    private fun recordingAgyScript(promptLog: Path, stopReason: String?, afterTurn: String = ":"): String {
        val stopField = if (stopReason == null) "" else """\"stopReason\":\"$stopReason\","""
        return """
            #!/usr/bin/env bash
            set -euo pipefail
            while IFS= read -r line; do
              if [[ "${'$'}line" == *'"method":"initialize"'* ]]; then
                id=${'$'}(echo "${'$'}line" | sed -n 's/.*"id":\([0-9]*\).*/\1/p')
                echo "{\"jsonrpc\":\"2.0\",\"id\":${'$'}id,\"result\":{\"protocolVersion\":1,\"agentCapabilities\":{\"promptCapabilities\":{\"image\":true}}}}"
              elif [[ "${'$'}line" == *'"method":"session/new"'* ]]; then
                id=${'$'}(echo "${'$'}line" | sed -n 's/.*"id":\([0-9]*\).*/\1/p')
                echo "{\"jsonrpc\":\"2.0\",\"id\":${'$'}id,\"result\":{\"sessionId\":\"sess-rec\",\"configOptions\":[{\"id\":\"model\",\"currentValue\":\"gem-4-neon\",\"options\":[{\"value\":\"gem-4-neon\",\"name\":\"Gemini 4 Neon\"}]}]}}"
              elif [[ "${'$'}line" == *'"method":"session/set_config_option"'* ]]; then
                id=${'$'}(echo "${'$'}line" | sed -n 's/.*"id":\([0-9]*\).*/\1/p')
                echo "{\"jsonrpc\":\"2.0\",\"id\":${'$'}id,\"result\":{}}"
              elif [[ "${'$'}line" == *'"method":"session/prompt"'* ]]; then
                echo "${'$'}line" >> "$promptLog"
                id=${'$'}(echo "${'$'}line" | sed -n 's/.*"id":\([0-9]*\).*/\1/p')
                echo "{\"jsonrpc\":\"2.0\",\"method\":\"session/update\",\"params\":{\"sessionId\":\"sess-rec\",\"update\":{\"sessionUpdate\":\"agent_message_chunk\",\"content\":{\"type\":\"text\",\"text\":\"partial\"}}}}"
                echo "{\"jsonrpc\":\"2.0\",\"id\":${'$'}id,\"result\":{$stopField\"usage\":{\"inputTokens\":10,\"outputTokens\":5}}}"
                $afterTurn
              fi
            done
        """.trimIndent()
    }

    private fun failThenSucceedAgyScript(countFile: Path): String = """
        #!/usr/bin/env bash
        set -euo pipefail
        while IFS= read -r line; do
          if [[ "${'$'}line" == *'"method":"initialize"'* ]]; then
            id=${'$'}(echo "${'$'}line" | sed -n 's/.*"id":\([0-9]*\).*/\1/p')
            echo "{\"jsonrpc\":\"2.0\",\"id\":${'$'}id,\"result\":{\"protocolVersion\":1,\"agentCapabilities\":{\"promptCapabilities\":{\"image\":true}}}}"
          elif [[ "${'$'}line" == *'"method":"session/new"'* ]]; then
            echo "start" >> "$countFile"
            id=${'$'}(echo "${'$'}line" | sed -n 's/.*"id":\([0-9]*\).*/\1/p')
            echo "{\"jsonrpc\":\"2.0\",\"id\":${'$'}id,\"result\":{\"sessionId\":\"sess-rec\",\"configOptions\":[{\"id\":\"model\",\"currentValue\":\"gem-4-neon\",\"options\":[{\"value\":\"gem-4-neon\",\"name\":\"Gemini 4 Neon\"}]}]}}"
          elif [[ "${'$'}line" == *'"method":"session/set_config_option"'* ]]; then
            id=${'$'}(echo "${'$'}line" | sed -n 's/.*"id":\([0-9]*\).*/\1/p')
            echo "{\"jsonrpc\":\"2.0\",\"id\":${'$'}id,\"result\":{}}"
          elif [[ "${'$'}line" == *'"method":"session/prompt"'* ]]; then
            id=${'$'}(echo "${'$'}line" | sed -n 's/.*"id":\([0-9]*\).*/\1/p')
            starts=${'$'}(wc -l < "$countFile")
            if [[ "${'$'}starts" -eq 1 ]]; then
              echo "{\"jsonrpc\":\"2.0\",\"id\":${'$'}id,\"result\":{\"stopReason\":\"cancelled\",\"usage\":{\"inputTokens\":10,\"outputTokens\":5}}}"
            else
              echo "{\"jsonrpc\":\"2.0\",\"id\":${'$'}id,\"result\":{\"stopReason\":\"end_turn\",\"usage\":{\"inputTokens\":10,\"outputTokens\":5}}}"
            fi
          fi
        done
    """.trimIndent()

    private fun writeFakeAgy(script: String): Path {
        val file = tempDir.resolve("fake-agy-${System.nanoTime()}.sh")
        Files.writeString(file, script + "\n")
        file.toFile().setExecutable(true)
        return file
    }

    private companion object {
        const val BROKEN_REPLY = "A response attempt was discarded due to a generation error"
        const val BLOCKED_REPLY = "A response attempt was blocked by content safety filters"
    }

    private object NoopSink : DoorAgySink {
        override suspend fun onThinking(text: String) = Unit

        override suspend fun onText(text: String) = Unit

        override suspend fun onToolUse(id: String, name: String, inputJson: String) = Unit
    }
}
