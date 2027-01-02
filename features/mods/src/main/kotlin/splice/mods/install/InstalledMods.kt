package splice.mods.install

import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import splice.core.util.Cancellables
import splice.core.util.HandledFailures
import splice.core.util.JsonScalars
import splice.core.util.SafeFailureText
import splice.mods.ModFolderCheck
import splice.mods.ModNames
import splice.mods.ModRuntimeStatus
import splice.mods.PendingMods
import splice.mods.grant.ModGrants
import splice.mods.sessions.InstalledModNames
import splice.storage.config.StatePaths
import splice.storage.io.SecureFile
import java.io.IOException
import java.nio.file.AccessDeniedException
import java.nio.file.Files
import java.nio.file.LinkOption.NOFOLLOW_LINKS
import java.nio.file.Path

/** The daemon's installed roster. Readers see a snapshot; only management writes stage files and replace it. */
public class InstalledMods(paths: StatePaths) : InstalledModNames {
    private val directory = paths.modsDir.toAbsolutePath().normalize()
    private val installed = directory.resolve("installed")
    private val file = directory.resolve("mods.json")
    private val hashes = ModHashes()
    internal val bun = ModBun(paths.envReader)

    @Volatile
    public var runtime: ModRuntimeStatus = PendingMods

    @Volatile
    public var unreadable: String? = null
        private set

    @Volatile
    public var rosterWarning: String? = null
        private set

    @Volatile
    private var records: Map<String, ModRecord> = emptyMap()

    private val present = MutableStateFlow(false)
    public val presence: StateFlow<Boolean> = present.asStateFlow()

    // Never serialize a folder discovery or let a management mutation adopt its private snapshot.
    @Volatile private var folders = emptyMap<String, InstalledMod>()

    init {
        reloadFromDisk()
    }

    internal val grants = ModGrants(directory, records.values.map { InstalledMod(it, installed) })

    public fun all(): List<InstalledMod> {
        refreshIfUnreadable()
        return names().mapNotNull(::find)
    }

    public fun find(name: String): InstalledMod? {
        refreshIfUnreadable()
        return records[name]?.let { InstalledMod(it, installed) } ?: folders[name]
    }

    override fun names(): Set<String> = records.keys + folders.keys

    /** Names of the global mods, installed or discovered; project packages keep their own names. */
    public fun globalNames(): Set<String> = records.keys + folders.values.filter { it.project == null }.map { it.name }

    @Synchronized
    public fun discover(name: String, mod: InstalledMod?): Boolean {
        if (mod != null && name in records) return false
        folders = if (mod == null) folders - name else folders + (name to mod)
        present.value = records.isNotEmpty() || folders.isNotEmpty()
        return true
    }

    @Synchronized
    public fun install(input: ModInstall): InstalledMod {
        refreshIfUnreadable()
        recoverCorruptRosterForInstall()
        val source = source(input)
        if (input.linked) {
            val record = ModRecord(
                manifest = ModFolderCheck(source).check().requireManifest(),
                source = source.toString(),
                linkedPath = source.toString(),
                bunPath = input.bunPath,
            )
            val mod = InstalledMod(record, installed)
            // Replacing a copied mod with a link removes only the managed copy.
            if (records[mod.name]?.linkedPath == null && mod.name in records) {
                withStage { it.publish(mod, payload = null) { save(mod) } }
            } else {
                save(mod)
            }
            return mod.also(grants::accept)
        }
        return withStage { staged ->
            val root = staged.unpack(source)
            val manifest = ModFolderCheck(root).check().requireManifest()
            val mod = InstalledMod(ModRecord(manifest, source.toString(), bunPath = input.bunPath), installed)
            hashes.record(root, staged.hash, mod.source)
            staged.publish(mod, root) { save(mod) }
            mod.also(grants::accept)
        }
    }

    @Synchronized
    public fun switch(name: String, requested: ModSwitch): InstalledMod {
        val current = requireMod(name)
        if (!requested.enabled) return save(InstalledMod(current.record.copy(enabled = false), installed))
        if (!requested.accept) {
            val verdict = current.verify()
            if (verdict is HashVerdict.Refused) throw ModRefusal(verdict.why, ModRefusal.Kind.CONFLICT)
        }
        val updated = if (requested.accept || current.linked) current.refreshManifest() else current.record
        val mod = InstalledMod(updated.copy(enabled = true), installed)
        if (requested.accept && !mod.linked) {
            withStage { staged ->
                hashes.record(mod.root, staged.hash, mod.source)
                staged.accept(mod) { save(mod) }
            }
        } else {
            save(mod)
        }
        if (requested.accept) grants.accept(mod)
        return mod
    }

    /** Grants the mod called [name] [capabilities]: an installed one, or one a mods folder holds. */
    @Synchronized
    public fun grant(name: String, capabilities: Set<String>): InstalledMod {
        val mod = folders[name] ?: requireMod(name)
        grants.grant(mod, capabilities)
        return mod
    }

    @Synchronized
    public fun remove(name: String): InstalledMod {
        val mod = requireMod(name)
        if (mod.linked) {
            persist(records - name)
        } else {
            withStage { it.publish(mod, payload = null) { persist(records - name) } }
        }
        grants.forget(mod)
        return mod
    }

    @Synchronized
    private fun refreshIfUnreadable() {
        if (unreadable != null) reloadFromDisk()
    }

    @Synchronized
    private fun reloadFromDisk() {
        val loaded = Cancellables.runCatchingBestEffort { read() }
        loaded.onFailure { failure ->
            HandledFailures.record("mods.installed.load", failure)
            val msg = "could not read the installed mod roster at $file: ${SafeFailureText.render(failure)}"
            unreadable = msg
            rosterWarning = msg
        }.onSuccess { result ->
            unreadable = null
            rosterWarning = result.warning
            records = result.records
            present.value = records.isNotEmpty() || folders.isNotEmpty()
        }
    }

    private fun recoverCorruptRosterForInstall() {
        val priorUnreadable = unreadable ?: return
        if (!Files.exists(file, NOFOLLOW_LINKS)) {
            unreadable = null
            rosterWarning = null
            return
        }
        // Only syntax/format damage is backed up and replaced; an OS permission error still surfaces cleanly. The
        // roster stays unreadable until the install is written: a refused one leaves the file for a repair to be read.
        val backup = directory.resolve("mods.json.bak")
        try {
            SecureFile.writeAtomic0600(backup, Files.readAllBytes(file))
            rosterWarning = "backed up corrupt mod roster to $backup ($priorUnreadable)"
        } catch (denied: AccessDeniedException) {
            throw IOException(priorUnreadable, denied)
        }
    }

    private fun requireMod(name: String): InstalledMod {
        refreshIfUnreadable()
        records[name]?.let { return InstalledMod(it, installed) }
        unreadable?.let { throw IOException(it) }
        throw ModRefusal("no installed mod named $name; see splice mod list", ModRefusal.Kind.MISSING)
    }

    private fun source(input: ModInstall): Path {
        val source = input.source
        val folder = Files.isDirectory(source, NOFOLLOW_LINKS)
        val file = Files.isRegularFile(source, NOFOLLOW_LINKS)
        val tarball = file && !input.linked
        if (!folder && !tarball) {
            val expected = if (input.linked) "a mod folder" else "a mod folder or tarball"
            throw ModRefusal("$source is not $expected; give the path to one")
        }
        val real = source.toRealPath()
        val includesState = folder && directory.startsWith(real)
        if (real.startsWith(directory) || includesState) {
            throw ModRefusal("choose a source outside the mod state folder that does not contain it")
        }
        return real
    }

    private inline fun <T> withStage(block: (ModStage) -> T): T {
        ModPrivateDir.create(directory)
        ModPrivateDir.create(installed)
        return ModStage(installed).use(block)
    }

    private fun save(mod: InstalledMod): InstalledMod {
        persist(records + (mod.name to mod.record))
        return mod
    }

    private fun persist(next: Map<String, ModRecord>) {
        ModPrivateDir.create(directory)
        SecureFile.writeAtomic0600(file, Json.encodeToString(next.values.toList()))
        records = next
        unreadable = null
        folders = folders - next.keys
        present.value = next.isNotEmpty() || folders.isNotEmpty()
    }

    private data class LoadedRoster(val records: Map<String, ModRecord>, val warning: String?)

    /** The entry with its mod's name; null when it is not a mod record or its name is not one a mod can have. */
    private fun named(element: JsonElement): Pair<String, ModRecord>? {
        val record = Cancellables.runCatchingBestEffort {
            Json.decodeFromJsonElement(ModRecord.serializer(), element)
        }.onFailure { HandledFailures.record("mods.installed.decode_entry", it) }.getOrNull() ?: return null
        val name = JsonScalars.str(record.manifest, "name")?.takeIf(ModNames::isModName) ?: return null
        return name to record
    }

    private fun read(): LoadedRoster {
        if (!Files.exists(file)) return LoadedRoster(emptyMap(), null)
        val text = Files.readString(file)
        val array = Json.parseToJsonElement(text) as? JsonArray
            ?: throw IOException("mods.json must be a JSON array")
        val valid = LinkedHashMap<String, ModRecord>()
        var skipped = 0
        for (element in array) {
            val named = named(element)
            if (named == null || named.first in valid) skipped += 1 else valid[named.first] = named.second
        }
        val warning = if (skipped > 0) {
            val noun = if (skipped == 1) "1 invalid mod entry" else "$skipped invalid mod entries"
            "skipped $noun in $file while loading healthy mods"
        } else {
            null
        }
        return LoadedRoster(valid, warning)
    }
}
