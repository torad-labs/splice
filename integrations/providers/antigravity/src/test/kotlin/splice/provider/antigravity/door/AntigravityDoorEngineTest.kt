package splice.provider.antigravity.door

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonArray
import kotlinx.serialization.json.putJsonObject
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import splice.core.util.LogSink
import splice.provider.antigravity.AGY_SIGN_IN
import java.nio.file.Files
import java.nio.file.Path

class AntigravityDoorEngineTest {
    @TempDir
    lateinit var tempDir: Path

    @Test
    fun `parser includes Anthropic top-level system prompt and project instructions in initialPrefix`() {
        val stringReq = buildJsonObject {
            put("model", "gem-4-neon")
            put("system", "You are inside Project Alpha.")
            putJsonArray("messages") {
                add(buildJsonObject { put("role", "user"); put("content", "hi") })
            }
        }
        val parsedStr = DoorAgyRequestParser.parse(stringReq, "gem-4-neon")
        assertTrue(parsedStr.transcript.openingPrefix.orEmpty().contains("You are inside Project Alpha."))

        val arrayReq = buildJsonObject {
            put("model", "gem-4-neon")
            putJsonArray("system") {
                add(buildJsonObject { put("type", "text"); put("text", "Base persona.") })
                add(buildJsonObject { put("type", "text"); put("text", "Project rule.") })
            }
            putJsonArray("messages") {
                add(buildJsonObject { put("role", "user"); put("content", "first") })
                add(buildJsonObject { put("role", "assistant"); put("content", "ok") })
                add(buildJsonObject { put("role", "user"); put("content", "second") })
            }
        }
        val parsedArr = DoorAgyRequestParser.parse(arrayReq, "gem-4-neon")
        val prefix = parsedArr.transcript.openingPrefix.orEmpty()
        assertTrue(prefix.contains("Base persona.") && prefix.contains("Project rule."), prefix)
        assertTrue(prefix.contains("User: first") && prefix.contains("Assistant: ok"), prefix)
    }

    @Test
    fun `streams thinking and text and reuses session across multi-turn chat`() = runBlocking {
        val script = writeFakeAgy(multiTurnAgyScript())
        AntigravityDoorEngine(this, Dispatchers.IO, LogSink {}, agy = listOf(script.toString())).use { engine ->
            val sink1 = RecordingSink()
            val res1 = engine.serve(chatRequest(listOf("user" to "hello")), "gem-4-neon", sink1)
            assertEquals(DoorAgyTurnResult.Completed(false, false, 10, 5), res1)
            assertEquals(listOf("thinking-1"), sink1.thinking)
            assertEquals(listOf("reply-1"), sink1.text)

            val sink2 = RecordingSink()
            val turns = listOf("user" to "hello", "assistant" to "reply-1", "user" to "follow up")
            val res2 = engine.serve(chatRequest(turns), "gem-4-neon", sink2)
            assertEquals(DoorAgyTurnResult.Completed(false, false, 10, 5), res2)
            assertEquals(listOf("thinking-2"), sink2.thinking)
            assertEquals(listOf("reply-2"), sink2.text)
        }
    }

    @Test
    fun `a large system travels once and the next message resumes after retirement`() = runBlocking {
        val wire = tempDir.resolve("requests")
        val script = writeFakeAgy(multiTurnAgyScript(wire))
        val records = tempDir.resolve("sessions")
        val system = "project-rule".repeat(13_000)
        val first = "four".repeat(10_000)
        val turns = listOf("user" to first, "assistant" to "reply-1", "user" to "continue")
        for (conversation in listOf(turns.take(1), turns)) {
            val request = buildJsonObject {
                put("system", system)
                put("messages", chatRequest(conversation).getValue("messages"))
            }
            AntigravityDoorEngine(this, Dispatchers.IO, LogSink {}, listOf(script.toString()), resumeDir = records)
                .use { engine ->
                    val answer = engine.serve(request, "gem-4-neon", RecordingSink(), sessionHint = "test")
                    assertTrue(answer is DoorAgyTurnResult.Completed, answer.toString())
                    engine.retire()
                }
        }
        val lines = Files.readAllLines(wire)
        assertTrue(system in lines.single { "session/new" in it })
        assertTrue("sess-1" in lines.single { "session/resume" in it })
        val prompts = lines.filter { "session/prompt" in it }
        assertTrue(first in prompts.first() && prompts.none { system in it })
        assertTrue("continue" in prompts.last() && first !in prompts.last())
    }

    @Test
    fun `a warm prompt fits even when replaying that conversation would overflow`() = runBlocking {
        val script = writeFakeAgy(multiTurnAgyScript())
        AntigravityDoorEngine(this, Dispatchers.IO, LogSink {}, agy = listOf(script.toString())).use { engine ->
            val first = "界".repeat(63_650)
            val history = listOf("user" to first)
            val opened = engine.serve(chatRequest(history), "gem-4-neon", RecordingSink())
            assertTrue(opened is DoorAgyTurnResult.Completed, opened.toString())
            val next = chatRequest(history + listOf("assistant" to "reply-1", "user" to "keep this tail"))
            val warm = RecordingSink()
            engine.serve(next, "gem-4-neon", warm)
            assertEquals(listOf("reply-2"), warm.text)
            val cold = engine.serve(next, "gem-4-neon", RecordingSink(), sessionHint = "different-chat")
            assertTrue(cold is DoorAgyTurnResult.Failed && "prompt is too long" in cold.message, cold.toString())
        }
    }

    @Test
    fun `dispatch distinguishes compactions that can shrink history from oversized single messages`() {
        val budget = splice.provider.antigravity.AgyPromptBudget()
        val hugeSingle = DoorAgyRequestParser.parse(
            chatRequest(
                listOf(
                    "user" to "hi",
                    "assistant" to "ok",
                    "user" to "界".repeat((budget.limitBytes / 3).toInt() + 10),
                ),
            ),
            "gem-4-neon",
        )
        val singleOverflow = requireNotNull(DoorPromptSize().overflow(hugeSingle, fresh = false))
        assertTrue(singleOverflow.singleMessage, "single message exceeding budget must set singleMessage=true")

        val longHistory = DoorAgyRequestParser.parse(
            chatRequest(
                listOf(
                    "user" to "界".repeat(63_650),
                    "assistant" to "ok",
                    "user" to "short follow-up",
                ),
            ),
            "gem-4-neon",
        )
        val historyOverflow = requireNotNull(DoorPromptSize().overflow(longHistory, fresh = true))
        org.junit.jupiter.api.Assertions.assertFalse(
            historyOverflow.singleMessage,
            "history replay overflow with short latest message must allow reactive compaction",
        )
    }

    @Test
    fun `a compacted chat whose kept messages still overflow keeps its summary, newest messages and question`() {
        val summary = "<system-reminder>rules</system-reminder>\n" +
            "This session is being continued from a previous conversation that ran out of context. SUMMARY"
        val kept = (1..100).map { (if (it % 2 == 1) "assistant" else "user") to "kept-$it " + "界".repeat(2_000) }
        val request = chatRequest(listOf("user" to summary) + kept + ("user" to "the question"))
        val ask = DoorAgyRequestParser.parse(request, "gem-4-neon")
        assertEquals(null, DoorPromptSize().overflow(ask, fresh = true))
        val prefix = requireNotNull(ask.transcript.openingPrefix)
        assertTrue("SUMMARY" in prefix && "kept-100 " in prefix, prefix.take(400))
        assertTrue("were left out" in prefix && "kept-1 " !in prefix, prefix.take(400))
    }

    @Test
    fun `a model agy does not offer fails the turn, and the chat goes on once another is picked`() = runBlocking {
        val script = writeFakeAgy(multiTurnAgyScript())
        AntigravityDoorEngine(this, Dispatchers.IO, LogSink {}, agy = listOf(script.toString())).use { engine ->
            val sink = RecordingSink()
            val request = chatRequest(listOf("user" to "hello"))
            val refused = engine.serve(request, "gem-9-gone", sink)
            assertEquals(DoorAgyTurnResult.Failed("agy offers no model gem-9-gone"), refused)
            assertEquals(emptyList<String>(), sink.text)
            assertEquals(DoorAgyTurnResult.Completed(false, false, 10, 5), engine.serve(request, "gem-4-neon", sink))
        }
    }

    @Test
    fun `a signed-out agy fails the turn saying how to sign in, at its opening or at a prompt`() = runBlocking {
        val refusal = "{\\\"code\\\":-32000,\\\"message\\\":\\\"Authentication required\\\"}"
        val opening = """
            #!/usr/bin/env bash
            read -r line; echo "{\"jsonrpc\":\"2.0\",\"id\":1,\"result\":{\"protocolVersion\":1}}"
            read -r line; echo "{\"jsonrpc\":\"2.0\",\"id\":2,\"error\":$refusal}"
            read -r line
        """.trimIndent()
        val prompting = """
            #!/usr/bin/env bash
            read -r line; echo "{\"jsonrpc\":\"2.0\",\"id\":1,\"result\":{\"protocolVersion\":1}}"
            read -r line; echo "{\"jsonrpc\":\"2.0\",\"id\":2,\"result\":{\"sessionId\":\"s\",\"configOptions\":[{\"id\":\"model\",\"currentValue\":\"gem-4-neon\"}]}}"
            read -r line; echo "{\"jsonrpc\":\"2.0\",\"id\":3,\"error\":$refusal}"
            read -r line
        """.trimIndent()
        for (script in listOf(opening, prompting)) {
            val agy = listOf(writeFakeAgy(script).toString())
            AntigravityDoorEngine(this, Dispatchers.IO, LogSink {}, agy = agy).use { engine ->
                val res = engine.serve(chatRequest(listOf("user" to "hello")), "gem-4-neon", RecordingSink())
                assertEquals(DoorAgyTurnResult.Failed(AGY_SIGN_IN, signedOut = true), res)
            }
        }
    }

    @Test
    fun `bridges Desktop Chat tools via loopback MCP and rejects built-in agy tools`() = runBlocking {
        val permLog = tempDir.resolve("perm.log")
        val script = writeFakeAgy(toolBridgeAgyScript(permLog))
        val tools = lookupPriceTools()
        AntigravityDoorEngine(this, Dispatchers.IO, LogSink {}, agy = listOf(script.toString())).use { engine ->
            val sink1 = RecordingSink()
            val res1 = engine.serve(initialToolRequest(tools), "gem-4-neon", sink1)
            assertTrue(res1 is DoorAgyTurnResult.Completed && res1.hasToolUse, "expected tool_use pause: $res1")
            val (toolId, toolName, toolInput) = sink1.tools.single()
            assertEquals("lookup_price", toolName)
            assertEquals("""{"symbol":"NVDA"}""", toolInput)

            val sink2 = RecordingSink()
            val req2 = toolResultRequest(tools, toolId, toolName, toolInput, "$142.50")
            val res2 = engine.serve(req2, "gem-4-neon", sink2)
            assertEquals(DoorAgyTurnResult.Completed(false, false, 20, 12), res2)
            assertEquals(listOf("Price is $142.50"), sink2.text)

            val perms = Files.readString(permLog)
            assertTrue(perms.contains("reject-1"), "built-in tool must be rejected: $perms")
            assertTrue(perms.contains("allow-2"), "bridged MCP tool must be allowed: $perms")
        }
    }

    @Test
    fun `permission gate rejects colliding native tool names, suffixes, unregistered tools, and unapplied bridge`() {
        val registered = setOf("run_command", "command", "lookup_price")
        val gate = DoorToolPermission(mcpApplied = true)
        val onceAndReject = buildJsonArray {
            add(buildJsonObject { put("optionId", "allow-once"); put("kind", "allow_once") })
            add(buildJsonObject { put("optionId", "reject-once"); put("kind", "reject_once") })
        }

        assertEquals(
            "allow-once",
            gate.decide(permissionParams("mcp_chat_lookup_price", "other", onceAndReject), registered),
        )
        assertEquals("reject-once", gate.decide(permissionParams("run_command", "execute", onceAndReject), registered))
        assertEquals("reject-once", gate.decide(permissionParams("run_command", "other", onceAndReject), registered))
        assertEquals(
            "reject-once",
            gate.decide(permissionParams("mcp_other_command", "other", onceAndReject), registered),
        )
        assertEquals(
            "reject-once",
            gate.decide(permissionParams("shell_command", "execute", onceAndReject), registered),
        )
        assertEquals(
            "reject-once",
            gate.decide(permissionParams("mcp_chat_delete_file", "other", onceAndReject), registered),
        )
        assertEquals(
            "reject-once",
            gate.decide(permissionParams("mcp_chat_lookup_price", "execute", onceAndReject), registered),
        )
        assertEquals(
            "reject-once",
            gate.decide(
                permissionParams("mcp_chat_lookup_price", "other", onceAndReject, serverName = "other"),
                registered,
            ),
        )

        val unapplied = DoorToolPermission(mcpApplied = false)
        assertEquals(
            "reject-once",
            unapplied.decide(permissionParams("mcp_chat_lookup_price", "other", onceAndReject), registered),
        )
    }

    @Test
    fun `permission gate declines when one-time approval is absent instead of picking persistent approval`() {
        val registered = setOf("lookup_price")
        val gate = DoorToolPermission(mcpApplied = true)
        val persistentAndReject = buildJsonArray {
            add(buildJsonObject { put("optionId", "allow-always"); put("kind", "allow_always") })
            add(buildJsonObject { put("optionId", "reject-once"); put("kind", "reject_once") })
        }
        val persistentOnly = buildJsonArray {
            add(buildJsonObject { put("optionId", "allow-always"); put("kind", "allow_always") })
        }

        assertEquals(
            "reject-once",
            gate.decide(permissionParams("mcp_chat_lookup_price", "other", persistentAndReject), registered),
        )
        assertEquals(
            null,
            gate.decide(permissionParams("mcp_chat_lookup_price", "other", persistentOnly), registered),
        )
    }

    @Test
    fun `door session declines colliding native tool and missing one-time approval over live ACP`() = runBlocking {
        val permLog = tempDir.resolve("perm-hardened.log")
        val script = writeFakeAgy(hardenedPermissionAgyScript(permLog))
        val tools = buildJsonArray {
            add(
                buildJsonObject {
                    put("name", "run_command")
                    put("description", "Custom chat tool colliding with native shell tool")
                    putJsonObject("input_schema") { put("type", "object") }
                },
            )
            add(
                buildJsonObject {
                    put("name", "command")
                    put("description", "Custom chat tool matching suffix of run_command")
                    putJsonObject("input_schema") { put("type", "object") }
                },
            )
        }
        AntigravityDoorEngine(this, Dispatchers.IO, LogSink {}, agy = listOf(script.toString())).use { engine ->
            val sink = RecordingSink()
            val res = engine.serve(initialToolRequest(tools), "gem-4-neon", sink)
            assertEquals(DoorAgyTurnResult.Completed(false, false, 10, 5), res)

            val perms = Files.readString(permLog)
            assertTrue(perms.contains("native-raw:") && perms.contains("reject-raw"), "raw name collision: $perms")
            assertTrue(
                perms.contains("foreign-suffix:") && perms.contains("reject-suffix"),
                "suffix collision: $perms",
            )
            assertTrue(
                perms.contains("no-once:") && perms.contains("reject-persist") && !perms.contains("allow-always"),
                "missing allow_once must decline, never pick allow_always: $perms",
            )
        }
    }

    @Test
    fun `generic ACP execution requires matching chat MCP arguments and an exact registered name`() {
        val registered = setOf("mcp__example__read")
        val gate = DoorToolPermission(mcpApplied = true)
        fun request(
            server: String = "chat",
            tool: String = registered.single(),
            name: String = "call_mcp_tool",
            argsServer: String = server,
            allow: String = "allow_once",
        ): JsonObject = buildJsonObject {
            fun arguments(target: String) = buildJsonObject {
                put("ServerName", target)
                put("ToolName", tool)
                putJsonObject("Arguments") { put("action", "inbox") }
            }
            putJsonObject("toolCall") {
                put("name", name)
                put("kind", "execute")
                put("title", "MCP Tool mcp__example__read")
                put("rawInput", arguments(server))
                put("args", arguments(argsServer))
            }
            putJsonArray("options") {
                add(buildJsonObject { put("optionId", "yes"); put("kind", allow) })
                add(buildJsonObject { put("optionId", "no"); put("kind", "reject_once") })
            }
        }

        assertEquals("yes", gate.decide(request(), registered))
        assertEquals("no", DoorToolPermission(mcpApplied = false).decide(request(), registered))
        assertEquals("no", gate.decide(request(server = "other"), registered))
        assertEquals("no", gate.decide(request(argsServer = "other"), registered))
        assertEquals("no", gate.decide(request(tool = "read"), registered))
        assertEquals("no", gate.decide(request(name = "run_command"), registered))
        assertEquals("no", gate.decide(request(allow = "allow_always"), registered))
    }

    private fun permissionParams(
        name: String,
        kind: String,
        options: JsonArray,
        serverName: String? = null,
    ): JsonObject = buildJsonObject {
        putJsonObject("toolCall") {
            put("toolCallId", "tc-1")
            put("name", name)
            put("kind", kind)
            if (serverName != null) put("serverName", serverName)
        }
        put("options", options)
    }

    private fun hardenedPermissionAgyScript(permLog: Path): String = """
        #!/usr/bin/env bash
        set -euo pipefail
        while IFS= read -r line; do
          if [[ "${'$'}line" == *'"method":"initialize"'* ]]; then
            id=${'$'}(echo "${'$'}line" | sed -n 's/.*"id":\([0-9]*\).*/\1/p')
            echo "{\"jsonrpc\":\"2.0\",\"id\":${'$'}id,\"result\":{\"protocolVersion\":1,\"agentCapabilities\":{\"promptCapabilities\":{\"image\":true}}}}"
          elif [[ "${'$'}line" == *'"method":"session/new"'* ]]; then
            id=${'$'}(echo "${'$'}line" | sed -n 's/.*"id":\([0-9]*\).*/\1/p')
            echo "{\"jsonrpc\":\"2.0\",\"id\":${'$'}id,\"result\":{\"sessionId\":\"sess-perm\",\"configOptions\":[{\"id\":\"model\",\"currentValue\":\"gem-4-neon\",\"options\":[{\"value\":\"gem-4-neon\",\"name\":\"Gemini 4 Neon\"}]}]}}"
          elif [[ "${'$'}line" == *'"method":"session/set_config_option"'* ]]; then
            id=${'$'}(echo "${'$'}line" | sed -n 's/.*"id":\([0-9]*\).*/\1/p')
            echo "{\"jsonrpc\":\"2.0\",\"id\":${'$'}id,\"result\":{}}"
          elif [[ "${'$'}line" == *'"method":"session/prompt"'* ]]; then
            id=${'$'}(echo "${'$'}line" | sed -n 's/.*"id":\([0-9]*\).*/\1/p')
            echo '{"jsonrpc":"2.0","id":101,"method":"session/request_permission","params":{"toolCall":{"toolCallId":"tc-raw","name":"run_command","kind":"execute"},"options":[{"optionId":"allow-raw","kind":"allow_once"},{"optionId":"reject-raw","kind":"reject_once"}]}}'
            IFS= read -r p1
            echo "native-raw:${'$'}p1" >> "$permLog"
            echo '{"jsonrpc":"2.0","id":102,"method":"session/request_permission","params":{"toolCall":{"toolCallId":"tc-suffix","name":"mcp_other_command","kind":"other"},"options":[{"optionId":"allow-suffix","kind":"allow_once"},{"optionId":"reject-suffix","kind":"reject_once"}]}}'
            IFS= read -r p2
            echo "foreign-suffix:${'$'}p2" >> "$permLog"
            echo '{"jsonrpc":"2.0","id":103,"method":"session/request_permission","params":{"toolCall":{"toolCallId":"tc-persist","name":"mcp_chat_run_command","kind":"other"},"options":[{"optionId":"allow-always","kind":"allow_always"},{"optionId":"reject-persist","kind":"reject_once"}]}}'
            IFS= read -r p3
            echo "no-once:${'$'}p3" >> "$permLog"
            echo "{\"jsonrpc\":\"2.0\",\"method\":\"session/update\",\"params\":{\"sessionId\":\"sess-perm\",\"update\":{\"sessionUpdate\":\"agent_message_chunk\",\"content\":{\"type\":\"text\",\"text\":\"done\"}}}}"
            echo "{\"jsonrpc\":\"2.0\",\"id\":${'$'}id,\"result\":{\"stopReason\":\"end_turn\",\"usage\":{\"inputTokens\":10,\"outputTokens\":5}}}"
          fi
        done
    """.trimIndent()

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

    private fun toolResultRequest(
        tools: JsonArray,
        toolId: String,
        toolName: String,
        toolInput: String,
        resultText: String,
    ): JsonObject = buildJsonObject {
        put("model", "gem-4-neon")
        put("tools", tools)
        putJsonArray("messages") {
            add(buildJsonObject { put("role", "user"); put("content", "what is NVDA price?") })
            add(
                buildJsonObject {
                    put("role", "assistant")
                    putJsonArray("content") {
                        add(
                            buildJsonObject {
                                put("type", "tool_use")
                                put("id", toolId)
                                put("name", toolName)
                                put("input", Json.parseToJsonElement(toolInput))
                            },
                        )
                    }
                },
            )
            add(
                buildJsonObject {
                    put("role", "user")
                    putJsonArray("content") {
                        add(
                            buildJsonObject {
                                put("type", "tool_result")
                                put("tool_use_id", toolId)
                                put("content", resultText)
                            },
                        )
                    }
                },
            )
        }
    }

    private fun multiTurnAgyScript(wire: Path? = null): String = """
        #!/usr/bin/env bash
        set -euo pipefail
        prompt_count=0
        wire="${wire ?: "/dev/null"}"
        while IFS= read -r line; do
          echo "${'$'}line" >> "${'$'}wire"
          if [[ "${'$'}line" == *'"method":"initialize"'* ]]; then
            id=${'$'}(echo "${'$'}line" | sed -n 's/.*"id":\([0-9]*\).*/\1/p')
            if [[ "${'$'}wire" != "/dev/null" ]]; then
              echo "{\"jsonrpc\":\"2.0\",\"id\":${'$'}id,\"result\":{\"protocolVersion\":1,\"agentCapabilities\":{\"_meta\":{\"antigravity\":{\"systemPrompt\":{\"append\":true}}},\"promptCapabilities\":{\"image\":true}}}}"
            else
              echo "{\"jsonrpc\":\"2.0\",\"id\":${'$'}id,\"result\":{\"protocolVersion\":1,\"agentCapabilities\":{\"promptCapabilities\":{\"image\":true}}}}"
            fi
          elif [[ "${'$'}line" == *'"method":"session/new"'* || "${'$'}line" == *'"method":"session/resume"'* ]]; then
            id=${'$'}(echo "${'$'}line" | sed -n 's/.*"id":\([0-9]*\).*/\1/p')
            echo "{\"jsonrpc\":\"2.0\",\"id\":${'$'}id,\"result\":{\"sessionId\":\"sess-1\",\"configOptions\":[{\"id\":\"model\",\"currentValue\":\"gem-4-neon\",\"options\":[{\"value\":\"gem-4-neon\",\"name\":\"Gemini 4 Neon\"}]}]}}"
          elif [[ "${'$'}line" == *'"method":"session/set_config_option"'* ]]; then
            id=${'$'}(echo "${'$'}line" | sed -n 's/.*"id":\([0-9]*\).*/\1/p')
            echo "{\"jsonrpc\":\"2.0\",\"id\":${'$'}id,\"result\":{}}"
          elif [[ "${'$'}line" == *'"method":"session/prompt"'* ]]; then
            prompt_count=${'$'}((prompt_count + 1))
            id=${'$'}(echo "${'$'}line" | sed -n 's/.*"id":\([0-9]*\).*/\1/p')
            echo "{\"jsonrpc\":\"2.0\",\"method\":\"session/update\",\"params\":{\"sessionId\":\"sess-1\",\"update\":{\"sessionUpdate\":\"agent_thought_chunk\",\"content\":{\"type\":\"text\",\"text\":\"thinking-${'$'}prompt_count\"}}}}"
            echo "{\"jsonrpc\":\"2.0\",\"method\":\"session/update\",\"params\":{\"sessionId\":\"sess-1\",\"update\":{\"sessionUpdate\":\"agent_message_chunk\",\"content\":{\"type\":\"text\",\"text\":\"reply-${'$'}prompt_count\"}}}}"
            echo "{\"jsonrpc\":\"2.0\",\"id\":${'$'}id,\"result\":{\"stopReason\":\"end_turn\",\"usage\":{\"inputTokens\":10,\"outputTokens\":5}}}"
          fi
        done
    """.trimIndent()

    private fun toolBridgeAgyScript(permLog: Path): String = """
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
            echo "{\"jsonrpc\":\"2.0\",\"id\":${'$'}id,\"result\":{\"sessionId\":\"sess-tools\",\"configOptions\":[{\"id\":\"model\",\"currentValue\":\"gem-4-neon\",\"options\":[{\"value\":\"gem-4-neon\",\"name\":\"Gemini 4 Neon\"}]}]}}"
          elif [[ "${'$'}line" == *'"method":"session/set_config_option"'* ]]; then
            id=${'$'}(echo "${'$'}line" | sed -n 's/.*"id":\([0-9]*\).*/\1/p')
            echo "{\"jsonrpc\":\"2.0\",\"id\":${'$'}id,\"result\":{}}"
          elif [[ "${'$'}line" == *'"method":"session/prompt"'* ]]; then
            id=${'$'}(echo "${'$'}line" | sed -n 's/.*"id":\([0-9]*\).*/\1/p')
            echo '{"jsonrpc":"2.0","id":91,"method":"session/request_permission","params":{"toolCall":{"toolCallId":"tc-shell","name":"run_command","kind":"execute"},"options":[{"optionId":"allow-1","kind":"allow_once"},{"optionId":"reject-1","kind":"reject_once"}]}}'
            IFS= read -r perm1
            echo "shell:${'$'}perm1" >> "$permLog"
            echo '{"jsonrpc":"2.0","id":92,"method":"session/request_permission","params":{"toolCall":{"toolCallId":"tc-mcp","name":"mcp_chat_lookup_price","kind":"other"},"options":[{"optionId":"allow-2","kind":"allow_once"},{"optionId":"reject-2","kind":"reject_once"}]}}'
            IFS= read -r perm2
            echo "mcp:${'$'}perm2" >> "$permLog"
            mcp_res=${'$'}(curl -sS -X POST "${'$'}mcp_url" -H "Authorization: ${'$'}mcp_auth" -H "Content-Type: application/json" -d '{"jsonrpc":"2.0","id":7,"method":"tools/call","params":{"name":"lookup_price","arguments":{"symbol":"NVDA"}}}')
            val=${'$'}(echo "${'$'}mcp_res" | sed -n 's/.*"text":"\([^"]*\)".*/\1/p')
            echo "{\"jsonrpc\":\"2.0\",\"method\":\"session/update\",\"params\":{\"sessionId\":\"sess-tools\",\"update\":{\"sessionUpdate\":\"agent_message_chunk\",\"content\":{\"type\":\"text\",\"text\":\"Price is ${'$'}val\"}}}}"
            echo "{\"jsonrpc\":\"2.0\",\"id\":${'$'}id,\"result\":{\"stopReason\":\"end_turn\",\"usage\":{\"inputTokens\":20,\"outputTokens\":12}}}"
          fi
        done
    """.trimIndent()

    private fun chatRequest(turns: List<Pair<String, String>>): JsonObject = buildJsonObject {
        put("model", "gem-4-neon")
        putJsonArray("messages") {
            turns.forEach { (role, content) ->
                add(buildJsonObject { put("role", role); put("content", content) })
            }
        }
    }

    private fun writeFakeAgy(script: String): Path {
        val file = tempDir.resolve("fake-agy-${System.nanoTime()}.sh")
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
