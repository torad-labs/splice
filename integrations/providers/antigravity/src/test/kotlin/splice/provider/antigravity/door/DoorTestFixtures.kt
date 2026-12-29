// What the door suites share: Desktop Chat's requests, a sink that records an answer, and the bash agy that opens a
// session and runs a test's own lines for each prompt.
package splice.provider.antigravity.door

import kotlinx.coroutines.CompletableDeferred
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonArray
import kotlinx.serialization.json.putJsonObject
import java.nio.file.Files
import java.nio.file.Path

/** One turn's answer as it arrived; completes [started] at agy's first thought. */
internal class RecordingSink(private val started: CompletableDeferred<Unit>? = null) : DoorAgySink {
    val thinking = mutableListOf<String>()
    val text = mutableListOf<String>()
    val tools = mutableListOf<Triple<String, String, String>>()

    override suspend fun onThinking(text: String) {
        thinking += text
        started?.complete(Unit)
    }

    override suspend fun onText(text: String) {
        this.text += text
    }

    override suspend fun onToolUse(id: String, name: String, inputJson: String) {
        tools += Triple(id, name, inputJson)
    }
}

internal object DoorTestFixtures {
    fun singleTool(name: String): JsonArray = buildJsonArray {
        add(
            buildJsonObject {
                put("name", name)
                putJsonObject("input_schema") { put("type", "object") }
            },
        )
    }

    fun lookupPriceTools(): JsonArray = buildJsonArray {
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

    fun chatRequest(text: String): JsonObject = buildJsonObject {
        put("model", "gem-4-neon")
        putJsonArray("messages") {
            add(buildJsonObject { put("role", "user"); put("content", text) })
        }
    }

    fun toolRequest(tools: JsonArray, text: String): JsonObject = buildJsonObject {
        put("model", "gem-4-neon")
        put("tools", tools)
        putJsonArray("messages") {
            add(buildJsonObject { put("role", "user"); put("content", text) })
        }
    }

    fun followUpWithTool(tools: JsonArray, first: String, reply: String, next: String): JsonObject = buildJsonObject {
        put("model", "gem-4-neon")
        put("tools", tools)
        putJsonArray("messages") {
            add(buildJsonObject { put("role", "user"); put("content", first) })
            add(buildJsonObject { put("role", "assistant"); put("content", reply) })
            add(buildJsonObject { put("role", "user"); put("content", next) })
        }
    }

    fun toolFollowUp(
        tools: JsonArray,
        firstUser: String,
        calls: List<Triple<String, String, String>>,
        results: List<String>,
        correction: String? = null,
    ): JsonObject = buildJsonObject {
        put("model", "gem-4-neon")
        put("tools", tools)
        putJsonArray("messages") {
            add(buildJsonObject { put("role", "user"); put("content", firstUser) })
            add(
                buildJsonObject {
                    put("role", "assistant")
                    putJsonArray("content") {
                        calls.forEach { (id, name, input) ->
                            add(
                                buildJsonObject {
                                    put("type", "tool_use")
                                    put("id", id)
                                    put("name", name)
                                    put("input", Json.parseToJsonElement(input))
                                },
                            )
                        }
                    }
                },
            )
            add(
                buildJsonObject {
                    put("role", "user")
                    putJsonArray("content") {
                        calls.zip(results).forEach { (call, result) ->
                            add(
                                buildJsonObject {
                                    put("type", "tool_result")
                                    put("tool_use_id", call.first)
                                    put("content", result)
                                },
                            )
                        }
                        if (correction != null) {
                            add(DoorToolRpc.text(correction))
                            add(
                                buildJsonObject {
                                    put("type", "image")
                                    putJsonObject("source") {
                                        put("type", "base64")
                                        put("media_type", "image/jpeg")
                                        put("data", "SU1BR0U=")
                                    }
                                },
                            )
                        }
                    }
                },
            )
        }
    }

    fun writeScript(dir: Path, script: String): Path {
        val file = dir.resolve("fake-agy-${System.nanoTime()}.sh")
        Files.writeString(file, script + "\n")
        file.toFile().setExecutable(true)
        return file
    }

    /** An agy that answers `initialize`, opens session [session] and takes every option, then runs [onPrompt] for each
     *  prompt: `$line` is the prompt, `$id` its id, `$mcp_url` and `$mcp_auth` the door's bridge. [onStart] runs once
     *  before anything is read, [onNew] before a session is opened. */
    fun agyScript(
        session: String,
        onPrompt: String,
        onStart: String = ":",
        onNew: String = ":",
        httpMcp: Boolean = false,
    ): String {
        val mcpCap = if (httpMcp) """\"mcpCapabilities\":{\"http\":true},""" else ""
        return """
        |#!/usr/bin/env bash
        |set -euo pipefail
        |mcp_url=""
        |mcp_auth=""
        |$onStart
        |while IFS= read -r line; do
        |  id=${'$'}(echo "${'$'}line" | sed -n 's/.*"id":\([0-9]*\).*/\1/p')
        |  if [[ "${'$'}line" == *'"method":"initialize"'* ]]; then
        |    echo "{\"jsonrpc\":\"2.0\",\"id\":${'$'}id,\"result\":{\"protocolVersion\":1,\"agentCapabilities\":{$mcpCap\"promptCapabilities\":{\"image\":true}}}}"
        |  elif [[ "${'$'}line" == *'"method":"session/new"'* ]]; then
        |    mcp_url=${'$'}(echo "${'$'}line" | sed -n 's/.*"url":"\([^"]*\)".*/\1/p')
        |    mcp_auth=${'$'}(echo "${'$'}line" | sed -n 's/.*"value":"\(Bearer [^"]*\)".*/\1/p')
        |    $onNew
        |    echo "{\"jsonrpc\":\"2.0\",\"id\":${'$'}id,\"result\":{\"sessionId\":\"$session\",\"configOptions\":[{\"id\":\"model\",\"currentValue\":\"gem-4-neon\",\"options\":[{\"value\":\"gem-4-neon\",\"name\":\"Gemini 4 Neon\"}]}]}}"
        |  elif [[ "${'$'}line" == *'"method":"session/set_config_option"'* ]]; then
        |    echo "{\"jsonrpc\":\"2.0\",\"id\":${'$'}id,\"result\":{}}"
        |  elif [[ "${'$'}line" == *'"method":"session/prompt"'* ]]; then
        |$onPrompt
        |  fi
        |done
        """.trimMargin()
    }
}
