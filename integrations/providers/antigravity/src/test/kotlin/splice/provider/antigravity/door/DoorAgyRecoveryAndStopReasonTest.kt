package splice.provider.antigravity.door

import kotlinx.coroutines.Dispatchers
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

    private fun recordingAgyScript(promptLog: Path, stopReason: String?): String {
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

    private object NoopSink : DoorAgySink {
        override suspend fun onThinking(text: String) = Unit

        override suspend fun onText(text: String) = Unit

        override suspend fun onToolUse(id: String, name: String, inputJson: String) = Unit
    }
}
