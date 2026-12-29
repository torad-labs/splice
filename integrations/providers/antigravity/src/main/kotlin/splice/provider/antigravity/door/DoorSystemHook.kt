// Delivers Desktop Chat's system instructions and fresh-session conversation history to `agy acp`
// through a one-shot PreInvocation hook over the session's authenticated loopback bridge, matching
// seatd's conversation-step path so client prompt paragraphs never enter Google's `systemInstruction`
// (`systemPrompt.append`) field, multi-turn history does not burn sequential MCP paging rounds,
// and no prompt text is written to disk.
package splice.provider.antigravity.door

import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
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
    private var location: Path? = null
    private var command = ""
    private var installed = 0

    // All pending steps belong to the current prompt, guarded by the bridge's mailbox lock.
    private val pending = mutableListOf<HookPart?>()

    // CREDENTIAL-WRITE-EXEMPT[2026-12-28]: ephemeral per-session .agents/hook-auth and .agents/hooks.json in /tmp/splice-agy-*, never a provider credential file
    fun install(folder: Path, port: Int, tokenHex: String) {
        val agents = Files.createDirectories(folder.resolve(DOOR_AGENTS_DIR))
        val authFile = agents.resolve(DOOR_HOOK_AUTH_FILE).toAbsolutePath()
        val auth = "header = \"Authorization: Bearer $tokenHex\"\n"
        SecureFile.writeAtomic0600(authFile, auth.toByteArray(Charsets.UTF_8))
        val quotedAuth = "'" + authFile.toString().replace("'", "'\\''") + "'"
        location = agents.resolve(DOOR_HOOKS_FILE)
        command = "curl -fsS -X POST -d @- -K $quotedAuth " +
            "http://127.0.0.1:$port$MCP_WIRE_PREFIX$DOOR_HOOK_SERVER"
        installed = 0
        configure()
    }

    // agy reloads hooks before each invocation. Publish all commands atomically before releasing an
    // MCP result or sending session/prompt. Only the path to the auth file goes into the commands.
    private fun configure() {
        val path = location ?: return
        val count = pending.size.coerceAtLeast(1)
        if (count == installed) return
        val hooks = buildJsonObject {
            putJsonObject(DOOR_HOOK_OWNER) {
                putJsonArray(DOOR_PRE_INVOCATION_EVENT) {
                    repeat(count) { part ->
                        val suffix = if (part == 0) "" else "?part=$part"
                        add(
                            buildJsonObject {
                                put("type", "command")
                                put("command", "$command$suffix || printf '{}'")
                                put("timeout", DOOR_HOOK_TIMEOUT_SECONDS)
                            },
                        )
                    }
                }
            }
        }
        SecureFile.writeAtomic0600(path, JsonWire.bytes(hooks))
        installed = count
    }

    fun stage(system: String? = null, history: String? = null, users: List<String> = emptyList()) {
        section(DOOR_HOOK_BRIEF_TITLE, system)
        section(DOOR_HOOK_HISTORY_TITLE, history)
        for (message in users) {
            for (part in DoorPageSlices().splitUtf8(message, DOOR_HOOK_STEP_UTF8_BYTES)) {
                append(buildJsonObject { put("userMessage", part) })
            }
        }
        configure()
    }

    private fun section(title: String, text: String?) {
        if (text.isNullOrBlank()) return
        val parts = DoorPageSlices().splitUtf8(text, DOOR_HOOK_STEP_UTF8_BYTES)
        parts.forEachIndexed { index, part ->
            val heading = if (parts.size > 1) "[$title, part ${index + 1} of ${parts.size}]" else "[$title]"
            append(
                buildJsonObject {
                    putJsonObject("systemMessage") {
                        put("systemMessage", "$heading\n$part")
                    }
                },
            )
        }
    }

    private fun append(step: JsonObject) {
        val bytes = JsonWire.byteSize(step) + 1 // comma between steps
        val current = pending.lastOrNull()
        val part = if (current == null || current.bytes + bytes > HOOK_BYTES) {
            HookPart().also { pending.add(it) }
        } else {
            current
        }
        part.steps.add(step)
        part.bytes += bytes
    }

    fun take(part: Int): String {
        val batch = pending.getOrNull(part) ?: return "{}"
        pending[part] = null
        if (pending.all { it == null }) clear()
        return JsonWire.string(buildJsonObject { put("injectSteps", JsonArray(batch.steps)) })
    }

    fun clear() {
        pending.clear()
    }

    private class HookPart {
        val steps = mutableListOf<JsonObject>()
        var bytes = 0L
    }
}

// why: agy discards an entire hook response above 1 MiB. Leave room for the envelope and
// measure the escaped JSON, including control characters, rather than the original UTF-8 text.
private const val HOOK_BYTES = 1_000_000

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
