package splice.desktop.steer

import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import splice.client.mcp.CLAUDE_PLUGIN_DIR
import splice.core.json.SpliceJson
import splice.core.util.HandledFailures
import splice.core.util.JsonScalars
import splice.core.util.LogSink
import splice.storage.config.MgmtKey
import splice.storage.config.StatePaths
import splice.storage.config.TurnKey
import splice.storage.io.PathProbe
import splice.storage.io.SecureFile
import java.io.IOException
import java.nio.file.Files
import java.nio.file.LinkOption
import java.nio.file.Path
import java.time.Instant

internal const val STEER_MOD_NAME: String = "splice-steer"

internal const val STEER_MOD_PLUGIN_ID: String = "splice-steer@local-desktop-app-uploads"

private const val STEER_MOD_VERSION: String = "1.0.0"
private const val KEY_PLUGINS: String = "plugins"
private const val KEY_VERSION: String = "version"
private const val KEY_ENABLED_PLUGINS: String = "enabledPlugins"
private const val KEY_INSTALLED_AT: String = "installedAt"

private sealed class JsonFileRead {
    data object Missing : JsonFileRead()
    data class Valid(val value: JsonObject) : JsonFileRead()
    data class Unreadable(val reason: String) : JsonFileRead()
}

/**
 * Lays the `splice-steer` Claude Code mod into each Desktop profile's `cowork_plugins` directory and enables it in
 * `installed_plugins.json` and `cowork_settings.json` — only when a pinned `torad-code.pub` key exists on disk.
 *
 * Files that already match are left untouched so running sessions are never unnecessarily reloaded. Unreadable or
 * malformed config files are logged and left untouched, and an explicit `false` in `enabledPlugins` is respected.
 */
public class DesktopSteerMod(
    private val paths: StatePaths,
    private val steerPaths: SignedSteerPaths,
    private val log: LogSink = LogSink {},
) {
    private val prettyJson = SpliceJson.pretty
    private val compactJson = SpliceJson.ignoreUnknown
    private val skippedAccountDirs = setOf("skills-plugin", "plugin-cache", "plugin-command")

    /** The private worker serves authenticated peers too. Only install the host mod with a pinned phone key. */
    public fun lay(port: Int) {
        val values = mapOf(
            "@mailbox@" to "http://127.0.0.1:$port/hooks/steer",
            "@runs@" to paths.stateDir.resolve("project-runs").toAbsolutePath().toString(),
            "@auth_file@" to TurnKey(MgmtKey(paths)).headerFile().toAbsolutePath().toString(),
        )
        val owner = paths.stateDir.resolve("project-owner")
        val hooks = Files.createDirectories(owner.resolve("hooks"))
        val metadata = Files.createDirectories(owner.resolve(CLAUDE_PLUGIN_DIR))
        writeIfChanged(metadata.resolve("plugin.json"), """{"name":"splice-project-owner","version":"1.0.0"}""")
        writeIfChanged(hooks.resolve("hooks.json"), """{"modules":["./owner.ts"]}""")
        writeIfChanged(hooks.resolve("owner.ts"), rendered("owner.ts", values))
        writeIfChanged(owner.resolve("project-cli.sh"), rendered("project-cli.sh", values))
        if (!steerPaths.hasPublicKey()) return
        for (orgDir in orgDirs()) {
            layInOrg(orgDir, values)
        }
    }

    /** Installs/refreshes the `splice-steer` mod in one specific Desktop org directory (used by tests and [lay]). */
    public fun layInOrg(orgDir: Path, values: Map<String, String>) {
        val coworkPlugins = orgDir.resolve("cowork_plugins")
        val pluginDir = coworkPlugins
            .resolve("uploads")
            .resolve("local-desktop-app-uploads")
            .resolve(STEER_MOD_NAME)
        val hooks = pluginDir.resolve("hooks")
        val targets = mapOf(
            "plugin.json" to pluginDir.resolve(CLAUDE_PLUGIN_DIR).resolve("plugin.json"),
            "hooks.json" to hooks.resolve("hooks.json"),
            "register.ts" to hooks.resolve("register.ts"),
        )
        targets.forEach { (name, file) ->
            val text = rendered(name, values)
            Files.createDirectories(file.parent)
            if (PathProbe.text(file) != text) SecureFile.writeAtomic0600(file, text)
        }
        registerInstalledPlugin(coworkPlugins.resolve("installed_plugins.json"), pluginDir.toAbsolutePath().toString())
        enablePlugin(orgDir.resolve("cowork_settings.json"))
    }

    private fun orgDirs(): List<Path> = steerPaths.desktopProfiles().flatMap(::orgDirsInProfile)

    private fun orgDirsInProfile(profile: Path): List<Path> {
        val sessionsRoot = profile.resolve("local-agent-mode-sessions")
        if (!Files.isDirectory(sessionsRoot, LinkOption.NOFOLLOW_LINKS)) return emptyList()
        return try {
            listSubdirs(sessionsRoot)
                .filter { it.fileName?.toString() !in skippedAccountDirs }
                .flatMap(::listSubdirs)
        } catch (failure: IOException) {
            HandledFailures.record("desktop.steer.mod_scan", failure)
            emptyList()
        }
    }

    private fun listSubdirs(dir: Path): List<Path> =
        Files.list(dir).use { stream ->
            stream.toList().filter { Files.isDirectory(it, LinkOption.NOFOLLOW_LINKS) }
        }

    private fun registerInstalledPlugin(file: Path, installPath: String) {
        val read = readJsonFile(file)
        if (read is JsonFileRead.Unreadable) {
            log("[desktop-steer] leaving unreadable $file untouched (${read.reason})\n")
            return
        }
        val existing = (read as? JsonFileRead.Valid)?.value
        val existingPlugins = (existing?.get(KEY_PLUGINS) as? JsonObject) ?: JsonObject(emptyMap())
        val currentEntry = (existingPlugins[STEER_MOD_PLUGIN_ID] as? JsonArray)?.firstOrNull() as? JsonObject
        if (isCurrentEntry(currentEntry, installPath)) return
        val updated = buildInstalledPluginsDoc(existing, existingPlugins, currentEntry, installPath)
        writeIfChanged(file, prettyJson.encodeToString(JsonObject.serializer(), updated) + "\n")
    }

    private fun buildInstalledPluginsDoc(
        existing: JsonObject?,
        existingPlugins: JsonObject,
        currentEntry: JsonObject?,
        installPath: String,
    ): JsonObject {
        val now = Instant.now().toString()
        val entry = buildJsonObject {
            put("scope", "user")
            put("installPath", installPath)
            put(KEY_VERSION, STEER_MOD_VERSION)
            put(KEY_INSTALLED_AT, JsonScalars.str(currentEntry, KEY_INSTALLED_AT) ?: now)
            put("lastUpdated", now)
        }
        val updatedPlugins = JsonObject(
            existingPlugins.toMutableMap().apply {
                put(STEER_MOD_PLUGIN_ID, buildJsonArray { add(entry) })
            },
        )
        return buildJsonObject {
            existing?.forEach { (k, v) -> if (k != KEY_PLUGINS && k != KEY_VERSION) put(k, v) }
            put(KEY_VERSION, 2)
            put(KEY_PLUGINS, updatedPlugins)
        }
    }

    private fun isCurrentEntry(entry: JsonObject?, installPath: String): Boolean {
        if (entry == null) return false
        return JsonScalars.str(entry, "installPath") == installPath &&
            JsonScalars.str(entry, KEY_VERSION) == STEER_MOD_VERSION
    }

    private fun enablePlugin(file: Path) {
        val existing = when (val read = readJsonFile(file)) {
            JsonFileRead.Missing -> null
            is JsonFileRead.Valid -> read.value
            is JsonFileRead.Unreadable -> {
                log("[desktop-steer] leaving unreadable $file untouched (${read.reason})\n")
                return
            }
        }
        val existingEnabled = (existing?.get(KEY_ENABLED_PLUGINS) as? JsonObject) ?: JsonObject(emptyMap())
        // Respect both an existing `true` and an explicit user-configured `false`.
        if (STEER_MOD_PLUGIN_ID in existingEnabled) return
        val updatedEnabled = JsonObject(
            existingEnabled.toMutableMap().apply {
                put(STEER_MOD_PLUGIN_ID, JsonPrimitive(true))
            },
        )
        val updated = buildJsonObject {
            existing?.forEach { (k, v) -> if (k != KEY_ENABLED_PLUGINS) put(k, v) }
            put(KEY_ENABLED_PLUGINS, updatedEnabled)
        }
        writeIfChanged(file, prettyJson.encodeToString(JsonObject.serializer(), updated) + "\n")
    }

    private fun readJsonFile(file: Path): JsonFileRead {
        if (!Files.exists(file, LinkOption.NOFOLLOW_LINKS)) return JsonFileRead.Missing
        val text = PathProbe.text(file) ?: return JsonFileRead.Unreadable("could not read file")
        val parsed = JsonScalars.strictObjectOrNull(compactJson, text)
            ?: return JsonFileRead.Unreadable("not a valid JSON object")
        return JsonFileRead.Valid(parsed)
    }

    private fun writeIfChanged(file: Path, text: String) {
        Files.createDirectories(file.parent)
        if (PathProbe.text(file) != text) SecureFile.writeAtomic0600(file, text)
    }

    private fun rendered(name: String, values: Map<String, String>): String {
        val resource = checkNotNull(Thread.currentThread().contextClassLoader.getResource("splice-steer/$name"))
        return values.entries.fold(resource.readText()) { body, (mark, value) -> body.replace(mark, word(value)) }
    }

    private fun word(value: String): String = value.replace("\\", "\\\\").replace("'", "\\'")
}
