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
import java.io.IOException
import java.nio.file.Files
import java.nio.file.Path
import java.util.concurrent.atomic.AtomicLong
import kotlin.time.Duration.Companion.milliseconds

class DoorAgyRecoveryAndStopReasonTest {
    private fun checkReplyContract() {
        val resource = checkNotNull(javaClass.getResourceAsStream("/acp-agy-reply-contract.json"))
        val replies = resource.bufferedReader().use { Json.parseToJsonElement(it.readText()).jsonArray }
        for (row in replies) {
            val message = row.jsonObject.getValue("message").jsonPrimitive.content
            val expected = row.jsonObject.getValue("continue").jsonPrimitive.content.toBooleanStrict()
            assertEquals(expected, DoorPromptReply.isBroken(DoorAgyTurnResult.Failed(message)), message)
        }
    }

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
                prompts[0][0].contains("Be concise.") && prompts[0][0].contains("[Tool lookup_price (toolu_1):"),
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
                val marker = "x-anthropic-billing-header: cc_version=2.1.284.${said.size}; cc_entrypoint=sdk-cli;"
                val request = buildJsonObject {
                    chat(said.toList()).forEach { (key, value) -> put(key, value) }
                    putJsonArray("system") {
                        add(buildJsonObject { put("type", "text"); put("text", marker) })
                    }
                }
                engine.serve(request, "gem-4-neon", NoopSink)
                return promptTexts(Files.readAllLines(promptLog).last())
            }
            // The scripted agy answers every prompt with "partial".
            assertEquals(listOf("hi"), ask("hi"))
            assertEquals(listOf("about ALPHA"), ask("hi", "partial", "about ALPHA"), "the same chat needs no replay")

            val edited = ask("hi", "partial", "about  ALPHA", "partial", "keep going")
            assertTrue("about  ALPHA" in edited.first(), "the spacing of user input changed")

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
        val paths = tempDir.resolve("workspaces")
        val script = writeFakeAgy(recordingAgyScript(promptLog, "end_turn", afterTurn = "exit 0"))
        val agyOutputs = Job()
        val scope = CoroutineScope(agyOutputs)
        AntigravityDoorEngine(
            scope,
            Dispatchers.IO,
            LogSink {},
            agy = listOf(script.toString()),
            resumeDir = tempDir.resolve("resume"),
        ).use { engine ->
            val answered = DoorAgyTurnResult.Completed(false, false, 10, 5)
            assertEquals(answered, engine.serve(chat(listOf("hi")), "gem-4-neon", NoopSink))
            // The one thing running in the scope reads agy's output, and it finishes once agy has ended.
            agyOutputs.children.toList().joinAll()

            val followUp = chat(listOf("hi", "partial", "and then?"))
            assertEquals(answered, engine.serve(followUp, "gem-4-neon", NoopSink))
        }
        val folders = Files.readAllLines(paths)
        assertEquals(2, folders.size)
        assertEquals(folders.first(), folders.last())
        assertTrue(Files.notExists(Path.of(folders.last())))
        val second = promptTexts(Files.readAllLines(promptLog).last())
        assertTrue("partial" in second.first() && second.last() == "and then?", "$second")
    }

    @Test
    fun `a reply Google keeps limiting is asked for again after each wait, then ends as limited`() = runBlocking {
        val promptLog = tempDir.resolve("limited.jsonl")
        val script = writeFakeAgy(limitedAgyScript(promptLog))
        val notices = mutableListOf<String>()
        val reader = object : DoorAgySink by NoopSink {
            override suspend fun onNotice(text: String) {
                notices += text
            }
        }
        val waits = listOf(20.milliseconds, 40.milliseconds)
        val engine = AntigravityDoorEngine(
            this,
            Dispatchers.IO,
            LogSink {},
            agy = listOf(script.toString()),
            limitWaits = waits,
        )
        val ended = engine.use { it.serve(chat(listOf("hi")), "gem-4-neon", reader) }
        assertEquals(DoorAgyTurnResult.Failed("Gemini is still limiting requests", limited = true), ended)
        val told = waits.map { "[Splice] Gemini is limiting requests. Continuing in $it. You can still steer or stop." }
        assertEquals(told, notices)
        val prompts = Files.readAllLines(promptLog).map(::promptTexts)
        assertEquals(listOf("hi"), prompts.first())
        val goOn = "Continue the interrupted turn"
        assertEquals(waits.map { goOn }, prompts.drop(1).map { it.single().take(goOn.length) })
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
            checkReplyContract()
            checkIntermediateTruncation()
            checkBrokenStream()
            val used = runWithStopReason("end_turn", cache = true)
            assertEquals(DoorAgyTurnResult.Completed(false, false, 42, 5, 32, 0), used)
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

    private suspend fun checkIntermediateTruncation() = kotlinx.coroutines.coroutineScope {
        val log = tempDir.resolve("multipart.jsonl")
        val script = writeFakeAgy(recordingAgyScript(log, "max_tokens"))
        val request = buildJsonObject {
            putJsonArray("messages") {
                add(
                    buildJsonObject {
                        put("role", "user")
                        putJsonArray("content") {
                            add(DoorToolRpc.text("界".repeat(70_000) + "last words"))
                            add(
                                buildJsonObject {
                                    put("type", "image")
                                    putJsonObject("source") {
                                        put("type", "base64")
                                        put("data", "SU1BR0U=")
                                        put("media_type", "image/jpeg")
                                    }
                                },
                            )
                        }
                    },
                )
            }
        }
        AntigravityDoorEngine(this, Dispatchers.IO, LogSink {}, agy = listOf(script.toString())).use { engine ->
            val answer = engine.serve(request, "gem-4-neon", NoopSink)
            assertTrue(answer is DoorAgyTurnResult.Completed && answer.incomplete)
            val sent = Files.readAllLines(log)
            assertEquals(2, sent.size)
            assertTrue("last words" in sent.last() && "SU1BR0U=" in sent.last())
            assertTrue("SU1BR0U=" !in sent.first())
        }
    }

    private suspend fun checkBrokenStream() = kotlinx.coroutines.coroutineScope {
        val log = tempDir.resolve("disconnected.jsonl")
        val script = writeFakeAgy(recordingAgyScript(log, "end_turn"))
        val disconnected = object : DoorAgySink by NoopSink {
            override suspend fun onText(text: String) {
                throw IOException("test stream closed")
            }
        }
        AntigravityDoorEngine(this, Dispatchers.IO, LogSink {}, agy = listOf(script.toString())).use { engine ->
            try {
                engine.serve(chat(listOf("hello")), "gem-4-neon", disconnected)
                error("expected the disconnected writer to throw")
            } catch (failure: IOException) {
                assertEquals("test stream closed", failure.message)
            }
            val next = chat(listOf("hello", "partial", "new question"))
            assertEquals(DoorAgyTurnResult.Completed(false, false, 10, 5), engine.serve(next, "gem-4-neon", NoopSink))
            assertTrue("new question" in Files.readAllLines(log).last())
        }
    }

    private suspend fun runWithStopReason(stopReason: String?, cache: Boolean = false): DoorAgyTurnResult {
        val promptLog = tempDir.resolve("stop-${stopReason ?: "missing"}-${System.nanoTime()}.jsonl")
        val plain = recordingAgyScript(promptLog, stopReason)
        val withCache = plain.replace(
            """\"inputTokens\":10""",
            """\"inputTokens\":10,\"cachedReadTokens\":32,\"cachedWriteTokens\":0""",
        )
        val script = writeFakeAgy(if (cache) withCache else plain)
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
                pwd >> "$tempDir/workspaces"
                echo "${'$'}line" >> "$promptLog"
                id=${'$'}(echo "${'$'}line" | sed -n 's/.*"id":\([0-9]*\).*/\1/p')
                echo "{\"jsonrpc\":\"2.0\",\"method\":\"session/update\",\"params\":{\"sessionId\":\"sess-rec\",\"update\":{\"sessionUpdate\":\"agent_message_chunk\",\"content\":{\"type\":\"text\",\"text\":\"partial\"}}}}"
                echo "{\"jsonrpc\":\"2.0\",\"id\":${'$'}id,\"result\":{$stopField\"usage\":{\"inputTokens\":10,\"outputTokens\":5}}}"
                $afterTurn
              fi
            done
        """.trimIndent()
    }

    /** An agy that logs each prompt and fails it as Google's rate limit does, after its own retries. */
    private fun limitedAgyScript(promptLog: Path): String = """
        #!/usr/bin/env bash
        set -euo pipefail
        while IFS= read -r line; do
          id=${'$'}(echo "${'$'}line" | sed -n 's/.*"id":\([0-9]*\).*/\1/p')
          if [[ "${'$'}line" == *'"method":"initialize"'* ]]; then
            echo "{\"jsonrpc\":\"2.0\",\"id\":${'$'}id,\"result\":{\"protocolVersion\":1,\"agentCapabilities\":{}}}"
          elif [[ "${'$'}line" == *'"method":"session/new"'* ]]; then
            echo "{\"jsonrpc\":\"2.0\",\"id\":${'$'}id,\"result\":{\"sessionId\":\"sess-rec\",\"configOptions\":[{\"id\":\"model\",\"currentValue\":\"gem-4-neon\",\"options\":[{\"value\":\"gem-4-neon\",\"name\":\"Gemini 4 Neon\"}]}]}}"
          elif [[ "${'$'}line" == *'"method":"session/set_config_option"'* ]]; then
            echo "{\"jsonrpc\":\"2.0\",\"id\":${'$'}id,\"result\":{}}"
          elif [[ "${'$'}line" == *'"method":"session/prompt"'* ]]; then
            echo "${'$'}line" >> "$promptLog"
            echo "{\"jsonrpc\":\"2.0\",\"id\":${'$'}id,\"error\":{\"code\":-32603,\"message\":\"A response attempt was discarded due to a generation error\",\"data\":{\"status\":\"RESOURCE_EXHAUSTED\"}}}"
          fi
        done
    """.trimIndent()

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

    private object NoopSink : DoorAgySink {
        override suspend fun onThinking(text: String) = Unit

        override suspend fun onText(text: String) = Unit

        override suspend fun onToolUse(id: String, name: String, inputJson: String) = Unit
    }
}
