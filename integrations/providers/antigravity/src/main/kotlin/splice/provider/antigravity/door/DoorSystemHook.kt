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
import java.util.UUID

internal class DoorSystemHook {
    private var location: Path? = null
    private var command = ""
    private var url = ""
    private var generation = UUID.randomUUID()
    private var batchId = 0L
    val complete: Boolean get() = pending.isEmpty()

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
        command = "curl -fsS -X POST -K $quotedAuth"
        url = "http://127.0.0.1:$port$MCP_WIRE_PREFIX$DOOR_HOOK_SERVER"
        configure()
    }

    // agy can cache these commands for all MCP continuations of a prompt. Rebind them
    // when opening a mailbox, even if the first invocation has no context.
    // A detached result can arrive while a different prompt is streaming.
    // Never retroactively require that prompt to acknowledge the new instructions.
    private val deferred = mutableListOf<Pair<String?, String?>>()

    fun defer(system: String?, history: String?) {
        deferred.add(system to history)
    }

    fun beginInvocation() {
        if (deferred.isEmpty()) configure() else releaseDeferred()
    }

    fun releaseDeferred() {
        for ((system, history) in deferred) stage(system, history)
        deferred.clear()
    }

    fun configure() {
        val path = location ?: return
        val count = pending.size.coerceAtLeast(1)
        val hooks = buildJsonObject {
            putJsonObject(DOOR_HOOK_OWNER) {
                putJsonArray(DOOR_PRE_INVOCATION_EVENT) {
                    repeat(count) { part ->
                        add(
                            buildJsonObject {
                                put("type", "command")
                                put("command", commandFor(part))
                                put("timeout", DOOR_HOOK_TIMEOUT_SECONDS)
                            },
                        )
                    }
                }
            }
        }
        SecureFile.writeAtomic0600(path, JsonWire.bytes(hooks))
    }

    // A cached command spans multiple batches. Snapshot the batch once per invocation.
    // A delayed ACK (even one from an empty fetch) must never confirm later instructions.
    private fun commandFor(part: Int): String {
        val snapshot = "batch=\$($command '$url?batch=$generation') || exit 1"
        val fetch = "$command -d @- '$url?part=$part&generation=$generation&batch='\$batch"
        val ack = "$command -o /dev/null '$url?ack=$part&generation=$generation&batch='\${batch:-$batchId}"
        return "$snapshot; $fetch && $ack"
    }

    fun stage(system: String? = null, history: String? = null, users: List<String> = emptyList()) {
        val hasContext = !system.isNullOrBlank() || !history.isNullOrBlank()
        if (!hasContext && users.isEmpty()) return
        if (complete) batchId++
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
        val current = pending.lastOrNull()?.takeUnless { it.issued }
        val part = if (current == null || current.bytes + bytes > HOOK_BYTES) {
            HookPart().also { pending.add(it) }
        } else {
            current
        }
        part.steps.add(step)
        part.bytes += bytes
    }

    fun query(part: Int, ack: Boolean = false): String {
        val operation = if (ack) "ack" else "part"
        return "$operation=$part&generation=$generation&batch=$batchId"
    }

    /** The command confirms only after curl has written the entire response to its stdout.
     * Until then an issued part is uncertain, never available for another fetch. */
    fun handle(request: String?): String? {
        if (request == "batch=$generation") return batchId.toString()
        val part = request?.substringBefore('&')?.substringAfter('=')?.toIntOrNull() ?: return null
        return when (request) {
            query(part) -> issue(part)
            query(part, true) -> confirm(part)
            else -> null
        }
    }

    private fun issue(part: Int): String? {
        val batch = pending.getOrNull(part) ?: return "{}"
        if (batch.issued) return null
        batch.issued = true
        return JsonWire.string(buildJsonObject { put("injectSteps", JsonArray(batch.steps)) })
    }

    private fun confirm(part: Int): String? {
        val batch = pending.getOrNull(part) ?: return "{}"
        if (!batch.issued) return null
        pending[part] = null
        if (pending.all { it == null }) pending.clear()
        return "{}"
    }

    // A null slot is an acknowledged part. Neither it nor a fetched part may be replayed.
    val untouched: Boolean get() = pending.all { it != null && !it.issued }

    fun retire(carry: Boolean = false) {
        generation = UUID.randomUUID()
        if (!carry) pending.clear()
    }

    private class HookPart {
        val steps = mutableListOf<JsonObject>()
        var issued = false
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
