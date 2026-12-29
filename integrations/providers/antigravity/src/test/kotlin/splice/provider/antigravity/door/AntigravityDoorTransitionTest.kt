// Transition-level regression tests for Antigravity Desktop Chat door bridge:
// 1. Preserving the complete latest tool_result across idle eviction and engine restart.
// 2. Honest L3 failure reporting for cancelled, interrupted, truncated, and abnormal ACP endings.
package splice.provider.antigravity.door

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonArray
import kotlinx.serialization.json.putJsonObject
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import splice.core.util.LogSink
import splice.core.util.WallClock
import splice.provider.antigravity.PromptBlocks
import java.nio.file.Files
import java.nio.file.Path
import java.util.concurrent.atomic.AtomicInteger

class AntigravityDoorTransitionTest {
    @TempDir
    lateinit var tempDir: Path

    private val scriptIds = AtomicInteger(0)

    @Test
    fun `paused tools survive pool pressure and use full history after their owner shuts down`() = runBlocking {
        val promptLog = tempDir.resolve("live-prompts.log")
        val sessionLog = tempDir.resolve("live-sessions.log")
        val script = writeFakeAgy(evictionToolAgyScript(promptLog, sessionLog))
        val tools = lookupPriceTools()
        val other = RecordingSink()
        var now = 1_000L
        AntigravityDoorEngine(
            this,
            Dispatchers.IO,
            LogSink {},
            agy = listOf(script.toString()),
            maxSessions = 1,
            idleTtlMs = 5_000L,
            clock = WallClock { now },
        ).use { engine ->
            val first = RecordingSink()
            engine.serve(initialToolRequest(tools), "gem-4-neon", first)
            val (id, name, input) = first.tools.single()
            now += 10_000L
            val paused = engine.serve(initialToolRequest(tools), "gem-4-neon", other, sessionHint = "another chat")
            assertTrue(paused is DoorAgyTurnResult.Completed && paused.hasToolUse, "second chat paused: $paused")
            val follow = toolResultRequest(tools, ToolCallSpec(id, name, input), "detail-".repeat(400) + "TAIL_MARKER")
            val answer = RecordingSink()
            val result = engine.serve(follow, "gem-4-neon", answer)
            assertEquals(DoorAgyTurnResult.Completed(false, false, 20, 12), result)
            assertEquals(listOf("Live result"), answer.text)
            assertTrue(answer.tools.isEmpty(), "the pending tool was never repeated")
            assertEquals(2, Files.readAllLines(sessionLog).size, "one process per conversation")
            assertEquals(2, Files.readAllLines(promptLog).size, "no repeated user prompt")
        }
        // The other chat still has a pending tool when the engine shuts down. Replay its result exactly once.
        AntigravityDoorEngine(this, Dispatchers.IO, LogSink {}, agy = listOf(script.toString())).use { engine ->
            val (toolId, toolName, toolInput) = other.tools.single()
            assertEquals("lookup_price", toolName)
            val longResult = "\$142.50 | " + "detail-".repeat(400) + "TAIL_RESULT_MARKER"
            assertTrue(longResult.length > 2_500, "fixture must exceed historical snippet cap")
            val sink2 = RecordingSink()
            val req2 = toolResultRequest(tools, ToolCallSpec(toolId, toolName, toolInput), longResult)
            val res2 = engine.serve(req2, "gem-4-neon", sink2, sessionHint = "another chat")
            assertEquals(DoorAgyTurnResult.Completed(false, false, 20, 12), res2)
            assertTrue(sink2.tools.isEmpty(), "replacement session must not re-invoke the completed tool")
            assertEquals(listOf("Continued with completed tool result"), sink2.text)

            val openedSessions = Files.readAllLines(sessionLog).filter { it.isNotBlank() }
            assertEquals(3, openedSessions.size, "lost owner must be replaced: $openedSessions")
            val prompts = Files.readAllLines(promptLog).filter { it.isNotBlank() }
            assertEquals(3, prompts.size, "only the lost owner needs another prompt: $prompts")
            val replacementPrompt = prompts.last()
            assertTrue("what is NVDA price?" in replacementPrompt, replacementPrompt)
            assertTrue("lookup_price" in replacementPrompt && toolId in replacementPrompt, replacementPrompt)
            assertTrue("\$142.50" in replacementPrompt, replacementPrompt)
            assertTrue("TAIL_RESULT_MARKER" in replacementPrompt, "latest tool result must not be truncated")
        }
    }

    // GOOD TEST: it caught a real mistake (Nov 28 to Dec 28, 2026).
    @Test
    fun `tool result survives engine restart and preserves error status and accompanying user text`() = runBlocking {
        val promptLog = tempDir.resolve("restart-prompts.log")
        val sessionLog = tempDir.resolve("restart-sessions.log")
        val script = writeFakeAgy(evictionToolAgyScript(promptLog, sessionLog))
        val tools = lookupPriceTools()

        val toolCall = AntigravityDoorEngine(
            scope = this,
            io = Dispatchers.IO,
            log = LogSink {},
            agy = listOf(script.toString()),
            resumeDir = tempDir.resolve("resume"),
        ).use { engine1 ->
            val sink1 = RecordingSink()
            val res1 = engine1.serve(initialToolRequest(tools), "gem-4-neon", sink1)
            assertTrue(res1 is DoorAgyTurnResult.Completed && res1.hasToolUse, "turn 1 must pause: $res1")
            val first = initialToolRequest(tools)
            val steer = buildJsonObject {
                put("tools", tools)
                putJsonArray("messages") {
                    (first.getValue("messages") as JsonArray).forEach { add(it) }
                    add(buildJsonObject { put("role", "user"); put("content", "Include the last close.") })
                }
            }
            val receipt = RecordingSink()
            engine1.serve(steer, "gem-4-neon", receipt)
            assertTrue(receipt.text.single().contains("queued"))
            engine1.retire()
            sink1.tools.single()
        }

        // Brand-new engine instance simulates a daemon restart between turn 1 and turn 2.
        AntigravityDoorEngine(
            scope = this,
            io = Dispatchers.IO,
            log = LogSink {},
            agy = listOf(script.toString()),
            resumeDir = tempDir.resolve("resume"),
        ).use { engine2 ->
            val sink2 = RecordingSink()
            val req2 = toolResultRequest(
                tools = tools,
                call = ToolCallSpec(toolCall.first, toolCall.second, toolCall.third),
                resultText = "quote feed rate limited",
                isError = true,
                extraUserText = "Please explain the fallback.",
            )
            val res2 = engine2.serve(req2, "gem-4-neon", sink2)
            assertEquals(DoorAgyTurnResult.Completed(false, false, 20, 12), res2)

            val replacementPrompt = Files.readAllLines(promptLog).last { it.isNotBlank() }
            assertTrue("Tool error for lookup_price (${toolCall.first})" in replacementPrompt, replacementPrompt)
            assertTrue("Include the last close." in replacementPrompt, replacementPrompt)
            assertTrue("quote feed rate limited" in replacementPrompt, replacementPrompt)
            assertTrue("Please explain the fallback." in replacementPrompt, replacementPrompt)
        }
    }

    @Test
    fun `empty and parallel tool results after eviction are all preserved in replacement prompt`() {
        val req = buildJsonObject {
            put("model", "gem-4-neon")
            putJsonArray("messages") {
                add(buildJsonObject { put("role", "user"); put("content", "check both") })
                add(
                    buildJsonObject {
                        put("role", "assistant")
                        putJsonArray("content") {
                            add(toolUseBlock("toolu_a", "lookup_price", """{"symbol":"NVDA"}"""))
                            add(toolUseBlock("toolu_b", "ack_alert", """{"id":"42"}"""))
                        }
                    },
                )
                add(
                    buildJsonObject {
                        put("role", "user")
                        putJsonArray("content") {
                            add(toolResultBlock("toolu_a", "\$142.50", isError = false))
                            add(toolResultBlock("toolu_b", "", isError = false))
                        }
                    },
                )
            }
        }
        val parsed = DoorAgyRequestParser.parse(req, "gem-4-neon")
        val content = parsed.latestUserContent.toString()
        assertTrue("lookup_price (toolu_a)" in content && "\$142.50" in content, content)
        assertTrue("ack_alert (toolu_b)" in content && "(empty)" in content, content)
    }

    @Test
    fun `an image in the latest tool result rides beside its text in a replacement prompt`() {
        val req = Json.parseToJsonElement(
            """{"messages":[{"role":"user","content":[{"type":"tool_result","tool_use_id":"toolu_s","content":[""" +
                """{"type":"text","text":"the page"},""" +
                """{"type":"image","source":{"type":"base64","media_type":"image/png","data":"SU1BR0U="}}]}]}]}""",
        ).jsonObject
        val prompt = PromptBlocks(images = true).of(
            requireNotNull(DoorAgyRequestParser.parse(req, "gem-4-neon").latestUserContent),
        )
        val expected = Json.parseToJsonElement(
            """[{"type":"text","text":"[Tool result (toolu_s): the page\n(image)]"},""" +
                """{"type":"image","mimeType":"image/png","data":"SU1BR0U="}]""",
        )
        assertEquals(expected, prompt)
    }

    @Test
    fun `cancelled ACP stop reason mid-stream fails honestly and evicts session`() = runBlocking {
        val sessionLog = tempDir.resolve("cancelled-sessions.log")
        val script = writeFakeAgy(stopReasonSequenceAgyScript(sessionLog, "cancelled", "end_turn"))
        AntigravityDoorEngine(this, Dispatchers.IO, LogSink {}, agy = listOf(script.toString())).use { engine ->
            val sink1 = RecordingSink()
            val res1 = engine.serve(chatRequest("explain"), "gem-4-neon", sink1)
            assertTrue(res1 is DoorAgyTurnResult.Failed, "cancelled stop must fail honestly: $res1")
            assertTrue("cancelled" in (res1 as DoorAgyTurnResult.Failed).message, res1.message)
            assertEquals(listOf("Partial output"), sink1.text)

            val sink2 = RecordingSink()
            val res2 = engine.serve(chatRequest("explain"), "gem-4-neon", sink2)
            assertEquals(DoorAgyTurnResult.Completed(false, false, 10, 5), res2)
            val sessions = Files.readAllLines(sessionLog).filter { it.isNotBlank() }
            assertEquals(2, sessions.size, "failed cancelled session must be evicted: $sessions")
        }
    }

    @Test
    fun `mid-stream EOF after partial text fails honestly instead of clean completion`() = runBlocking {
        val script = writeFakeAgy(midStreamEofAgyScript())
        AntigravityDoorEngine(this, Dispatchers.IO, LogSink {}, agy = listOf(script.toString())).use { engine ->
            val sink = RecordingSink()
            val res = engine.serve(chatRequest("stream then drop"), "gem-4-neon", sink)
            assertTrue(res is DoorAgyTurnResult.Failed, "mid-stream EOF must fail honestly: $res")
            assertEquals(listOf("Halfway through"), sink.text)
        }
    }

    @Test
    fun `abnormal or missing ACP stop reasons fail honestly while max_tokens stays incomplete`() = runBlocking {
        val badStops = listOf(
            """"stopReason":"max_turn_requests"""",
            """"stopReason":"refusal"""",
            """"stopReason":"interrupted"""",
            "",
        )
        for (stopField in badStops) {
            val script = writeFakeAgy(singleResultPayloadAgyScript(stopField, omitResult = false))
            AntigravityDoorEngine(this, Dispatchers.IO, LogSink {}, agy = listOf(script.toString())).use { engine ->
                val res = engine.serve(chatRequest("check $stopField"), "gem-4-neon", RecordingSink())
                assertTrue(res is DoorAgyTurnResult.Failed, "stop [$stopField] must fail honestly: $res")
            }
        }

        val noResultScript = writeFakeAgy(singleResultPayloadAgyScript("", omitResult = true))
        AntigravityDoorEngine(this, Dispatchers.IO, LogSink {}, agy = listOf(noResultScript.toString())).use { engine ->
            val res = engine.serve(chatRequest("no result field"), "gem-4-neon", RecordingSink())
            assertTrue(res is DoorAgyTurnResult.Failed, "missing result must fail honestly: $res")
        }

        val capScript = writeFakeAgy(singleResultPayloadAgyScript(""""stopReason":"max_tokens"""", omitResult = false))
        AntigravityDoorEngine(this, Dispatchers.IO, LogSink {}, agy = listOf(capScript.toString())).use { engine ->
            val res = engine.serve(chatRequest("hit cap"), "gem-4-neon", RecordingSink())
            assertTrue(res is DoorAgyTurnResult.Completed, "max_tokens must complete as incomplete: $res")
            val completed = res as DoorAgyTurnResult.Completed
            assertFalse(completed.hasToolUse)
            assertTrue(completed.incomplete, "max_tokens must mark incomplete=true")
        }
    }

    private fun lookupPriceTools(): JsonArray = buildJsonArray {
        add(
            buildJsonObject {
                put("name", "lookup_price")
                put("description", "Lookup a ticker price")
                putJsonObject("input_schema") {
                    put("type", "object")
                    putJsonObject("properties") {
                        putJsonObject("symbol") { put("type", "string") }
                    }
                }
            },
        )
    }

    private fun initialToolRequest(tools: JsonArray): JsonObject = buildJsonObject {
        put("model", "gem-4-neon")
        put("tools", tools)
        putJsonArray("messages") {
            add(buildJsonObject { put("role", "user"); put("content", "what is NVDA price?") })
        }
    }

    private data class ToolCallSpec(val id: String, val name: String, val inputJson: String)

    private fun toolResultRequest(
        tools: JsonArray,
        call: ToolCallSpec,
        resultText: String,
        isError: Boolean = false,
        extraUserText: String? = null,
    ): JsonObject = buildJsonObject {
        put("model", "gem-4-neon")
        put("tools", tools)
        putJsonArray("messages") {
            add(buildJsonObject { put("role", "user"); put("content", "what is NVDA price?") })
            add(
                buildJsonObject {
                    put("role", "assistant")
                    putJsonArray("content") { add(toolUseBlock(call.id, call.name, call.inputJson)) }
                },
            )
            add(
                buildJsonObject {
                    put("role", "user")
                    putJsonArray("content") {
                        add(toolResultBlock(call.id, resultText, isError))
                        if (extraUserText != null) {
                            add(buildJsonObject { put("type", "text"); put("text", extraUserText) })
                        }
                    }
                },
            )
        }
    }

    private fun toolUseBlock(id: String, name: String, inputJson: String): JsonObject = buildJsonObject {
        put("type", "tool_use")
        put("id", id)
        put("name", name)
        put("input", Json.parseToJsonElement(inputJson))
    }

    private fun toolResultBlock(toolId: String, resultText: String, isError: Boolean): JsonObject = buildJsonObject {
        put("type", "tool_result")
        put("tool_use_id", toolId)
        put("content", resultText)
        if (isError) put("is_error", true)
    }

    private fun chatRequest(text: String): JsonObject = buildJsonObject {
        put("model", "gem-4-neon")
        putJsonArray("messages") {
            add(buildJsonObject { put("role", "user"); put("content", text) })
        }
    }

    private fun evictionToolAgyScript(promptLog: Path, sessionLog: Path): String = """
        #!/usr/bin/env bash
        set -euo pipefail
        mcp_url=""
        mcp_auth=""
        while IFS= read -r line; do
          if [[ "${'$'}line" == *'"method":"initialize"'* ]]; then
            id=${'$'}(echo "${'$'}line" | sed -n 's/.*"id":\([0-9]*\).*/\1/p')
            echo "{\"jsonrpc\":\"2.0\",\"id\":${'$'}id,\"result\":{\"protocolVersion\":1,\"agentCapabilities\":{\"promptCapabilities\":{\"image\":true}}}}"
          elif [[ "${'$'}line" == *'"method":"session/new"'* ]]; then
            id=${'$'}(echo "${'$'}line" | sed -n 's/.*"id":\([0-9]*\).*/\1/p')
            mcp_url=${'$'}(echo "${'$'}line" | sed -n 's/.*"url":"\([^"]*\)".*/\1/p')
            mcp_auth=${'$'}(echo "${'$'}line" | sed -n 's/.*"value":"\(Bearer [^"]*\)".*/\1/p')
            echo "new" >> "$sessionLog"
            echo "{\"jsonrpc\":\"2.0\",\"id\":${'$'}id,\"result\":{\"sessionId\":\"sess-evict\",\"configOptions\":[{\"id\":\"model\",\"currentValue\":\"gem-4-neon\",\"options\":[{\"value\":\"gem-4-neon\",\"name\":\"Gemini 4 Neon\"}]}]}}"
          elif [[ "${'$'}line" == *'"method":"session/set_config_option"'* ]]; then
            id=${'$'}(echo "${'$'}line" | sed -n 's/.*"id":\([0-9]*\).*/\1/p')
            echo "{\"jsonrpc\":\"2.0\",\"id\":${'$'}id,\"result\":{}}"
          elif [[ "${'$'}line" == *'"method":"session/prompt"'* ]]; then
            id=${'$'}(echo "${'$'}line" | sed -n 's/.*"id":\([0-9]*\).*/\1/p')
            echo "${'$'}line" >> "$promptLog"
            if [[ "${'$'}line" == *"for lookup_price ("* ]]; then
              echo "{\"jsonrpc\":\"2.0\",\"method\":\"session/update\",\"params\":{\"sessionId\":\"sess-evict\",\"update\":{\"sessionUpdate\":\"agent_message_chunk\",\"content\":{\"type\":\"text\",\"text\":\"Continued with completed tool result\"}}}}"
              echo "{\"jsonrpc\":\"2.0\",\"id\":${'$'}id,\"result\":{\"stopReason\":\"end_turn\",\"usage\":{\"inputTokens\":20,\"outputTokens\":12}}}"
            else
              mcp_res=${'$'}(curl -sS -X POST "${'$'}mcp_url" -H "Authorization: ${'$'}mcp_auth" -H "Content-Type: application/json" -d '{"jsonrpc":"2.0","id":7,"method":"tools/call","params":{"name":"lookup_price","arguments":{"symbol":"NVDA"}}}')
              [[ "${'$'}mcp_res" == *"TAIL_MARKER"* ]] || exit 1
              echo "{\"jsonrpc\":\"2.0\",\"method\":\"session/update\",\"params\":{\"sessionId\":\"sess-evict\",\"update\":{\"sessionUpdate\":\"agent_message_chunk\",\"content\":{\"type\":\"text\",\"text\":\"Live result\"}}}}"
              echo "{\"jsonrpc\":\"2.0\",\"id\":${'$'}id,\"result\":{\"stopReason\":\"end_turn\",\"usage\":{\"inputTokens\":20,\"outputTokens\":12}}}"
            fi
          fi
        done
    """.trimIndent()

    private fun stopReasonSequenceAgyScript(sessionLog: Path, firstStop: String, secondStop: String): String = """
        #!/usr/bin/env bash
        set -euo pipefail
        while IFS= read -r line; do
          if [[ "${'$'}line" == *'"method":"initialize"'* ]]; then
            id=${'$'}(echo "${'$'}line" | sed -n 's/.*"id":\([0-9]*\).*/\1/p')
            echo "{\"jsonrpc\":\"2.0\",\"id\":${'$'}id,\"result\":{\"protocolVersion\":1,\"agentCapabilities\":{\"promptCapabilities\":{\"image\":true}}}}"
          elif [[ "${'$'}line" == *'"method":"session/new"'* ]]; then
            id=${'$'}(echo "${'$'}line" | sed -n 's/.*"id":\([0-9]*\).*/\1/p')
            echo "new" >> "$sessionLog"
            echo "{\"jsonrpc\":\"2.0\",\"id\":${'$'}id,\"result\":{\"sessionId\":\"sess-stop\",\"configOptions\":[{\"id\":\"model\",\"currentValue\":\"gem-4-neon\",\"options\":[{\"value\":\"gem-4-neon\",\"name\":\"Gemini 4 Neon\"}]}]}}"
          elif [[ "${'$'}line" == *'"method":"session/set_config_option"'* ]]; then
            id=${'$'}(echo "${'$'}line" | sed -n 's/.*"id":\([0-9]*\).*/\1/p')
            echo "{\"jsonrpc\":\"2.0\",\"id\":${'$'}id,\"result\":{}}"
          elif [[ "${'$'}line" == *'"method":"session/prompt"'* ]]; then
            id=${'$'}(echo "${'$'}line" | sed -n 's/.*"id":\([0-9]*\).*/\1/p')
            count=${'$'}(wc -l < "$sessionLog" | tr -d ' ')
            stop="$firstStop"
            if [[ "${'$'}count" -ge 2 ]]; then stop="$secondStop"; fi
            echo "{\"jsonrpc\":\"2.0\",\"method\":\"session/update\",\"params\":{\"sessionId\":\"sess-stop\",\"update\":{\"sessionUpdate\":\"agent_message_chunk\",\"content\":{\"type\":\"text\",\"text\":\"Partial output\"}}}}"
            echo "{\"jsonrpc\":\"2.0\",\"id\":${'$'}id,\"result\":{\"stopReason\":\"${'$'}stop\",\"usage\":{\"inputTokens\":10,\"outputTokens\":5}}}"
          fi
        done
    """.trimIndent()

    private fun midStreamEofAgyScript(): String = """
        #!/usr/bin/env bash
        set -euo pipefail
        while IFS= read -r line; do
          if [[ "${'$'}line" == *'"method":"initialize"'* ]]; then
            id=${'$'}(echo "${'$'}line" | sed -n 's/.*"id":\([0-9]*\).*/\1/p')
            echo "{\"jsonrpc\":\"2.0\",\"id\":${'$'}id,\"result\":{\"protocolVersion\":1,\"agentCapabilities\":{\"promptCapabilities\":{\"image\":true}}}}"
          elif [[ "${'$'}line" == *'"method":"session/new"'* ]]; then
            id=${'$'}(echo "${'$'}line" | sed -n 's/.*"id":\([0-9]*\).*/\1/p')
            echo "{\"jsonrpc\":\"2.0\",\"id\":${'$'}id,\"result\":{\"sessionId\":\"sess-eof\",\"configOptions\":[{\"id\":\"model\",\"currentValue\":\"gem-4-neon\",\"options\":[{\"value\":\"gem-4-neon\",\"name\":\"Gemini 4 Neon\"}]}]}}"
          elif [[ "${'$'}line" == *'"method":"session/set_config_option"'* ]]; then
            id=${'$'}(echo "${'$'}line" | sed -n 's/.*"id":\([0-9]*\).*/\1/p')
            echo "{\"jsonrpc\":\"2.0\",\"id\":${'$'}id,\"result\":{}}"
          elif [[ "${'$'}line" == *'"method":"session/prompt"'* ]]; then
            echo "{\"jsonrpc\":\"2.0\",\"method\":\"session/update\",\"params\":{\"sessionId\":\"sess-eof\",\"update\":{\"sessionUpdate\":\"agent_message_chunk\",\"content\":{\"type\":\"text\",\"text\":\"Halfway through\"}}}}"
            exit 0
          fi
        done
    """.trimIndent()

    private fun singleResultPayloadAgyScript(stopField: String, omitResult: Boolean): String {
        val tail = if (omitResult) {
            """echo "{\"jsonrpc\":\"2.0\",\"id\":${'$'}id}""""
        } else {
            val body = if (stopField.isEmpty()) {
                """"usage":{"inputTokens":10,"outputTokens":5}"""
            } else {
                """$stopField,"usage":{"inputTokens":10,"outputTokens":5}"""
            }
            val escaped = body.replace("\"", "\\\"")
            """echo "{\"jsonrpc\":\"2.0\",\"id\":${'$'}id,\"result\":{$escaped}}""""
        }
        return """
            #!/usr/bin/env bash
            set -euo pipefail
            while IFS= read -r line; do
              if [[ "${'$'}line" == *'"method":"initialize"'* ]]; then
                id=${'$'}(echo "${'$'}line" | sed -n 's/.*"id":\([0-9]*\).*/\1/p')
                echo "{\"jsonrpc\":\"2.0\",\"id\":${'$'}id,\"result\":{\"protocolVersion\":1,\"agentCapabilities\":{\"promptCapabilities\":{\"image\":true}}}}"
              elif [[ "${'$'}line" == *'"method":"session/new"'* ]]; then
                id=${'$'}(echo "${'$'}line" | sed -n 's/.*"id":\([0-9]*\).*/\1/p')
                echo "{\"jsonrpc\":\"2.0\",\"id\":${'$'}id,\"result\":{\"sessionId\":\"sess-res\",\"configOptions\":[{\"id\":\"model\",\"currentValue\":\"gem-4-neon\",\"options\":[{\"value\":\"gem-4-neon\",\"name\":\"Gemini 4 Neon\"}]}]}}"
              elif [[ "${'$'}line" == *'"method":"session/set_config_option"'* ]]; then
                id=${'$'}(echo "${'$'}line" | sed -n 's/.*"id":\([0-9]*\).*/\1/p')
                echo "{\"jsonrpc\":\"2.0\",\"id\":${'$'}id,\"result\":{}}"
              elif [[ "${'$'}line" == *'"method":"session/prompt"'* ]]; then
                id=${'$'}(echo "${'$'}line" | sed -n 's/.*"id":\([0-9]*\).*/\1/p')
                echo "{\"jsonrpc\":\"2.0\",\"method\":\"session/update\",\"params\":{\"sessionId\":\"sess-res\",\"update\":{\"sessionUpdate\":\"agent_message_chunk\",\"content\":{\"type\":\"text\",\"text\":\"Chunk\"}}}}"
                $tail
              fi
            done
        """.trimIndent()
    }

    private fun writeFakeAgy(script: String): Path {
        val file = tempDir.resolve("fake-agy-${scriptIds.incrementAndGet()}.sh")
        Files.writeString(file, script + "\n")
        file.toFile().setExecutable(true)
        return file
    }

    private class RecordingSink : DoorAgySink {
        val thinking = mutableListOf<String>()
        val text = mutableListOf<String>()
        val tools = mutableListOf<Triple<String, String, String>>()

        override suspend fun onThinking(text: String) {
            thinking += text
        }

        override suspend fun onText(text: String) {
            this.text += text
        }

        override suspend fun onToolUse(id: String, name: String, inputJson: String) {
            tools += Triple(id, name, inputJson)
        }
    }
}
