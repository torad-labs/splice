// NEW: inspects and installs or migrates `~/.codex/hooks.json` for Splice's Codex peer hooks (docs/peers.md).
// Detects legacy `sh -c` / `jq` wrappers (which consume stdin so HarnessHook loses cwd) and wrong SessionEnd
// timeouts (e.g. 30s instead of 3s), migrating them to direct `splice peer codex attach|detach` while preserving
// custom splice binary paths, flags, symlink targets, and all unrelated user entries. Never touches `~/.gemini`.
package splice.sessions.peercontrol

import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonArray
import splice.core.config.UserHome
import splice.core.json.SpliceJson
import splice.core.parse.lenientJson
import splice.core.util.EnvReader
import splice.core.util.HandledFailures
import splice.core.util.JsonScalars
import splice.storage.io.SecureFile
import java.io.IOException
import java.nio.file.Files
import java.nio.file.Path

/** What inspecting `~/.codex/hooks.json` found. */
public enum class CodexHooksState {
    /** All three events run direct `splice peer codex attach|detach` with valid timeouts and no matcher. */
    CURRENT,

    /** File does not exist, or contains no splice peer codex hooks yet. */
    MISSING,

    /** Present with legacy shell wrappers, wrong SessionEnd timeout, unexpected matchers, or missing events. */
    NEEDS_MIGRATION,

    /** File exists but is unreadable or not valid JSON; never overwritten automatically. */
    UNREADABLE,
}

/** One read of `~/.codex/hooks.json`. */
public data class CodexHooksReading(
    public val file: Path,
    public val state: CodexHooksState,
    public val issues: List<String> = emptyList(),
)

/** Outcome of installing or migrating `~/.codex/hooks.json`. */
public sealed class CodexHooksOutcome {
    public data class Written(public val file: Path, public val migrated: Boolean) : CodexHooksOutcome()

    public data class Current(public val file: Path) : CodexHooksOutcome()

    public data class Refused(public val file: Path, public val reason: String) : CodexHooksOutcome()
}

/** Reads, audits, and installs/migrates Splice's Codex peer hooks in `~/.codex/hooks.json`. */
public class CodexPeerHooks {
    private val commands = CodexHookCommands()

    /** Path to Codex's `hooks.json`, honouring `CODEX_HOME` when set, else `~/.codex/hooks.json`. */
    public fun hooksFile(home: Path, env: EnvReader): Path = UserHome.codexDir(env, home).resolve(CODEX_HOOKS_FILE)

    /** Read-only inspection of [file]. Never throws and never writes. */
    public fun inspect(file: Path): CodexHooksReading {
        if (!Files.exists(file)) return CodexHooksReading(file, CodexHooksState.MISSING)
        val root = readRoot(file)
            ?: return CodexHooksReading(file, CodexHooksState.UNREADABLE, listOf("not a valid JSON object"))
        val hooksEl = root[HOOKS_ROOT_KEY]
        return when {
            hooksEl == null -> CodexHooksReading(file, CodexHooksState.MISSING)
            hooksEl is JsonObject -> audit(file, hooksEl)
            else -> CodexHooksReading(file, CodexHooksState.UNREADABLE, listOf("`hooks` is not a JSON object"))
        }
    }

    /** Installs missing Codex peer hooks or migrates legacy/incomplete entries while preserving all other hooks. */
    public fun installOrMigrate(file: Path): CodexHooksOutcome {
        val current = inspect(file)
        return when (current.state) {
            CodexHooksState.CURRENT -> CodexHooksOutcome.Current(file)
            CodexHooksState.UNREADABLE ->
                CodexHooksOutcome.Refused(file, current.issues.joinToString("; ").ifBlank { "unreadable" })
            CodexHooksState.MISSING, CodexHooksState.NEEDS_MIGRATION ->
                writeMerged(file, migrated = current.state == CodexHooksState.NEEDS_MIGRATION)
        }
    }

    private fun writeMerged(file: Path, migrated: Boolean): CodexHooksOutcome {
        val root = if (Files.exists(file)) {
            readRoot(file) ?: return CodexHooksOutcome.Refused(file, "not a valid JSON object")
        } else {
            JsonObject(emptyMap())
        }
        val mergedHooks = mergeHooksObject(root[HOOKS_ROOT_KEY])
            ?: return CodexHooksOutcome.Refused(file, "cannot merge non-standard hooks layout")
        val mergedRoot = LinkedHashMap<String, JsonElement>(root)
        mergedRoot[HOOKS_ROOT_KEY] = mergedHooks
        val text = SpliceJson.pretty.encodeToString(JsonObject.serializer(), JsonObject(mergedRoot)) + "\n"
        return persist(file, text, migrated)
    }

    private fun mergeHooksObject(rawHooks: JsonElement?): JsonObject? {
        val existingHooks = if (rawHooks == null) {
            JsonObject(emptyMap())
        } else if (rawHooks is JsonObject) {
            rawHooks
        } else {
            return null
        }
        val mergedHooks = LinkedHashMap<String, JsonElement>(existingHooks)
        for (spec in requiredSpecs) {
            val updated = updateEvent(existingHooks[spec.event], spec) ?: return null
            mergedHooks[spec.event] = updated
        }
        return JsonObject(mergedHooks)
    }

    private fun persist(file: Path, text: String, migrated: Boolean): CodexHooksOutcome = try {
        val target = resolveWriteTarget(file)
        target.parent?.let(Files::createDirectories)
        if (Files.isRegularFile(target)) {
            val backup = target.resolveSibling("${target.fileName}.bak")
            SecureFile.writeAtomic0600(backup, Files.readString(target))
        }
        SecureFile.writeAtomic0600(target, text)
        CodexHooksOutcome.Written(file, migrated = migrated)
    } catch (e: IOException) {
        CodexHooksOutcome.Refused(file, e::class.simpleName ?: "IOException")
    }

    /** Follows a symlink so atomic replacement updates the link target rather than clobbering the symlink itself. */
    private fun resolveWriteTarget(file: Path): Path {
        if (!Files.isSymbolicLink(file)) return file
        return try {
            file.toRealPath()
        } catch (failure: IOException) {
            HandledFailures.record("capability.codex_hooks.resolve_symlink", failure)
            val linkTarget = Files.readSymbolicLink(file)
            if (linkTarget.isAbsolute) linkTarget else file.toAbsolutePath().parent.resolve(linkTarget).normalize()
        }
    }

    private fun audit(file: Path, hooks: JsonObject): CodexHooksReading {
        val issues = mutableListOf<String>()
        val missingEvents = mutableListOf<String>()
        var foundAny = false
        for (spec in requiredSpecs) {
            val entries = spliceEntries(hooks[spec.event])
            if (entries.isEmpty()) {
                missingEvents += spec.event
            } else {
                foundAny = true
                if (entries.size > 1) issues += "${spec.event} has ${entries.size} splice peer hook entries"
                entries.forEach { entry -> auditEntry(spec, entry, issues) }
            }
        }
        if (!foundAny) return CodexHooksReading(file, CodexHooksState.MISSING)
        missingEvents.forEach { event -> issues += "missing splice peer hook on $event" }
        val state = if (issues.isEmpty()) CodexHooksState.CURRENT else CodexHooksState.NEEDS_MIGRATION
        return CodexHooksReading(file, state, issues)
    }

    private fun auditEntry(spec: EventSpec, entry: SpliceEntry, issues: MutableList<String>) {
        if (!commands.isValidDirect(entry.command, spec.verb)) {
            issues += "${spec.event} uses legacy wrapper instead of direct `splice peer codex ${spec.verb}`"
            return
        }
        if (spec.exactTimeout && entry.timeout != spec.timeoutSeconds) {
            issues += "${spec.event} timeout is ${entry.timeout ?: "unset"} (expected ${spec.timeoutSeconds})"
        }
        if (!entry.matcher.isNullOrBlank()) {
            issues += "${spec.event} sets a matcher on splice's hook"
        }
    }

    private fun updateEvent(existing: JsonElement?, spec: EventSpec): JsonArray? {
        val array = if (existing == null) JsonArray(emptyList()) else existing as? JsonArray ?: return null
        val entries = spliceEntries(array)
        if (entries.singleOrNull()?.let(spec::isCurrent) == true) return array
        val prior = entries.firstOrNull()
        val command = commands.migrate(prior?.command, spec.verb)
        val timeout = prior?.timeout?.takeIf { !spec.exactTimeout && it > 0 } ?: spec.timeoutSeconds
        return buildJsonArray {
            array.mapNotNull(::stripSpliceFromGroup).forEach(::add)
            add(canonicalGroup(prior?.rawObject, command, timeout))
        }
    }

    /** Removes splice peer codex hooks from [element]; returns null when the group held only splice hooks. */
    private fun stripSpliceFromGroup(element: JsonElement): JsonElement? {
        val group = element as? JsonObject ?: return element
        val hooksArray = group[HOOKS_ROOT_KEY] as? JsonArray ?: return group
        val kept = hooksArray.filterNot { item ->
            (item as? JsonObject)?.let(::spliceCommand) != null
        }
        return when {
            kept.size == hooksArray.size -> group
            kept.isEmpty() -> null
            else -> JsonObject(LinkedHashMap<String, JsonElement>(group).apply { put(HOOKS_ROOT_KEY, JsonArray(kept)) })
        }
    }

    private fun canonicalGroup(prior: JsonObject?, command: String, timeoutSeconds: Int): JsonObject {
        val handler = LinkedHashMap<String, JsonElement>(prior ?: emptyMap())
        handler[TYPE_KEY] = JsonPrimitive(COMMAND_KEY)
        handler[COMMAND_KEY] = JsonPrimitive(command)
        handler[TIMEOUT_KEY] = JsonPrimitive(timeoutSeconds)
        return buildJsonObject {
            putJsonArray(HOOKS_ROOT_KEY) { add(JsonObject(handler)) }
        }
    }

    private fun spliceEntries(eventEl: JsonElement?): List<SpliceEntry> {
        val array = eventEl as? JsonArray ?: return emptyList()
        return array.mapNotNull { it as? JsonObject }.flatMap { group ->
            val matcher = JsonScalars.str(group, MATCHER_KEY)
            val items = group[HOOKS_ROOT_KEY] as? JsonArray ?: return@flatMap emptyList()
            items.mapNotNull { item ->
                val obj = item as? JsonObject
                val cmd = obj?.let(::spliceCommand)
                if (obj != null && cmd != null) {
                    SpliceEntry(cmd, JsonScalars.int(obj, TIMEOUT_KEY), matcher, obj)
                } else {
                    null
                }
            }
        }
    }

    /** The command [handler] runs when it is one of Splice's; null for any other, and for a type that runs none. */
    private fun spliceCommand(handler: JsonObject): String? = JsonScalars.str(handler, COMMAND_KEY)
        ?.takeIf { JsonScalars.str(handler, TYPE_KEY) == COMMAND_KEY && commands.isSpliceCommand(it) }

    private fun readRoot(file: Path): JsonObject? = try {
        JsonScalars.objectOrNull(lenientJson, Files.readString(file))
    } catch (failure: IOException) {
        HandledFailures.record("capability.codex_hooks.read_root", failure)
        null
    }

    private data class SpliceEntry(
        val command: String,
        val timeout: Int?,
        val matcher: String?,
        val rawObject: JsonObject,
    )

    private inner class EventSpec(
        val event: String,
        val verb: String,
        val timeoutSeconds: Int,
        val exactTimeout: Boolean,
    ) {
        fun isCurrent(entry: SpliceEntry): Boolean =
            commands.isValidDirect(entry.command, verb) &&
                (!exactTimeout || entry.timeout == timeoutSeconds) &&
                entry.matcher.isNullOrBlank()
    }

    private val requiredSpecs = listOf(
        EventSpec("SessionStart", "attach", CODEX_ATTACH_TIMEOUT_S, exactTimeout = false),
        EventSpec("UserPromptSubmit", "attach", CODEX_ATTACH_TIMEOUT_S, exactTimeout = false),
        EventSpec("SessionEnd", "detach", CODEX_DETACH_TIMEOUT_S, exactTimeout = true),
    )
}

private const val CODEX_HOOKS_FILE = "hooks.json"
private const val HOOKS_ROOT_KEY = "hooks"
private const val TYPE_KEY = "type"
private const val COMMAND_KEY = "command"
private const val TIMEOUT_KEY = "timeout"
private const val MATCHER_KEY = "matcher"

// why: docs/peers.md specifies 30s for attach hooks so cold-starting the daemon on SessionStart/UserPromptSubmit succeeds.
private const val CODEX_ATTACH_TIMEOUT_S = 30

// why: docs/peers.md specifies 3s for SessionEnd detach so Codex shutdown never stalls if the daemon is down.
private const val CODEX_DETACH_TIMEOUT_S = 3
