// Delivers Desktop Chat's system instructions and fresh-session conversation history to `agy acp`
// through a one-shot PreInvocation hook over the session's authenticated loopback bridge, matching
// seatd's conversation-step path so client prompt paragraphs never enter Google's `systemInstruction`
// (`systemPrompt.append`) field, multi-turn history does not burn sequential MCP paging rounds,
// and no prompt text is written to disk.
package splice.provider.antigravity.door

import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonArray
import kotlinx.serialization.json.putJsonObject
import splice.core.util.JsonWire
import splice.provider.antigravity.MCP_WIRE_PREFIX
import splice.storage.io.SecureFile
import java.nio.file.Files
import java.nio.file.Path

internal class DoorSystemHook {
    // CREDENTIAL-WRITE-EXEMPT[2026-12-28]: ephemeral per-session .agents/hook-auth and .agents/hooks.json in /tmp/splice-agy-*, never a provider credential file
    fun install(folder: Path, port: Int, tokenHex: String) {
        val agents = Files.createDirectories(folder.resolve(DOOR_AGENTS_DIR))
        val authFile = agents.resolve(DOOR_HOOK_AUTH_FILE).toAbsolutePath()
        val auth = "header = \"Authorization: Bearer $tokenHex\"\n"
        SecureFile.writeAtomic0600(authFile, auth.toByteArray(Charsets.UTF_8))
        val quotedAuth = "'" + authFile.toString().replace("'", "'\\''") + "'"
        val command = "curl -fsS -X POST -d @- -K $quotedAuth " +
            "http://127.0.0.1:$port$MCP_WIRE_PREFIX$DOOR_HOOK_SERVER || printf '{}'"
        val hooks = buildJsonObject {
            putJsonObject(DOOR_HOOK_OWNER) {
                putJsonArray(DOOR_PRE_INVOCATION_EVENT) {
                    add(
                        buildJsonObject {
                            put("type", "command")
                            put("command", command)
                            put("timeout", DOOR_HOOK_TIMEOUT_SECONDS)
                        },
                    )
                }
            }
        }
        SecureFile.writeAtomic0600(agents.resolve(DOOR_HOOKS_FILE), JsonWire.string(hooks).toByteArray(Charsets.UTF_8))
    }

    fun payload(system: String?, history: String? = null, users: List<String> = emptyList()): String {
        val slices = DoorPageSlices()
        val sections = buildList {
            system?.takeIf { it.isNotBlank() }?.let {
                add(DOOR_HOOK_BRIEF_TITLE to slices.splitUtf8(it, DOOR_HOOK_STEP_UTF8_BYTES))
            }
            history?.takeIf { it.isNotBlank() }?.let {
                add(DOOR_HOOK_HISTORY_TITLE to slices.splitUtf8(it, DOOR_HOOK_STEP_UTF8_BYTES))
            }
        }
        if (sections.isEmpty() && users.isEmpty()) return "{}"
        val body = buildJsonObject {
            putJsonArray("injectSteps") {
                for ((title, parts) in sections) {
                    parts.forEachIndexed { index, part ->
                        val heading = if (parts.size > 1) {
                            "[$title, part ${index + 1} of ${parts.size}]"
                        } else {
                            "[$title]"
                        }
                        add(
                            buildJsonObject {
                                putJsonObject("systemMessage") {
                                    put("systemMessage", "$heading\n$part")
                                }
                            },
                        )
                    }
                }
                for (message in users) {
                    for (part in slices.splitUtf8(message, DOOR_HOOK_STEP_UTF8_BYTES)) {
                        add(buildJsonObject { put("userMessage", part) })
                    }
                }
            }
        }
        return JsonWire.string(body)
    }
}

internal const val DOOR_HOOK_SERVER: String = "hook"
private const val DOOR_AGENTS_DIR = ".agents"
private const val DOOR_HOOKS_FILE = "hooks.json"
private const val DOOR_HOOK_AUTH_FILE = "hook-auth"
private const val DOOR_HOOK_OWNER = "splice-door"
private const val DOOR_PRE_INVOCATION_EVENT = "PreInvocation"
private const val DOOR_HOOK_BRIEF_TITLE = "Session instructions from Claude Desktop"
private const val DOOR_HOOK_HISTORY_TITLE = "Conversation history so far"

// why: keeps each injected PreInvocation systemMessage well under agy's ~49 KB per-step clip ceiling.
private const val DOOR_HOOK_STEP_UTF8_BYTES = 40_000

// why: bounds loopback PreInvocation hook delivery so a local hiccup cannot stall turn startup.
private const val DOOR_HOOK_TIMEOUT_SECONDS = 15
