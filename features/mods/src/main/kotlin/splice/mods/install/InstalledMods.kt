package splice.mods.install

import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.serialization.json.Json
import splice.core.util.Cancellables
import splice.core.util.HandledFailures
import splice.core.util.SafeFailureText
import splice.mods.ModFolderCheck
import splice.mods.ModNames
import splice.mods.ModRuntimeStatus
import splice.mods.PendingMods
import splice.mods.sessions.InstalledModNames
import splice.storage.config.StatePaths
import splice.storage.io.SecureFile
import java.io.IOException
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
    private val loaded = Cancellables.runCatchingBestEffort { read() }
    public val unreadable: String? = loaded.exceptionOrNull()?.let {
        "could not read the installed mod roster at $file: ${SafeFailureText.render(it)}"
    }

    @Volatile
    private var records = loaded.onFailure {
        HandledFailures.record("mods.installed.load", it)
    }.getOrNull().orEmpty()

    private val present = MutableStateFlow(records.isNotEmpty())
    public val presence: StateFlow<Boolean> = present.asStateFlow()

    // Never serialize a folder discovery or let a management mutation adopt its private snapshot.
    @Volatile private var folders = emptyMap<String, InstalledMod>()

    public fun all(): List<InstalledMod> = names().mapNotNull(::find)

    public fun find(name: String): InstalledMod? = records[name]?.let { InstalledMod(it, installed) } ?: folders[name]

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
        ready()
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
            return mod
        }
        return withStage { staged ->
            val root = staged.unpack(source)
            val manifest = ModFolderCheck(root).check().requireManifest()
            val mod = InstalledMod(ModRecord(manifest, source.toString(), bunPath = input.bunPath), installed)
            hashes.record(root, staged.hash, mod.source)
            staged.publish(mod, root) { save(mod) }
            mod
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
        return mod
    }

    private fun ready() {
        unreadable?.let { throw IOException(it) }
    }

    private fun requireMod(name: String): InstalledMod {
        ready()
        return records[name]?.let { InstalledMod(it, installed) }
            ?: throw ModRefusal("no installed mod named $name; see splice mod list", ModRefusal.Kind.MISSING)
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
        folders = folders - next.keys
        present.value = next.isNotEmpty() || folders.isNotEmpty()
    }

    private fun read(): Map<String, ModRecord> {
        if (!Files.exists(file)) return emptyMap()
        val text = Files.readString(file)
        val stored = Json.decodeFromString<List<ModRecord>>(text)
        val named = stored.associateBy { it.name }
        if (named.size != stored.size || !named.keys.all(ModNames::isModName)) {
            throw IOException("mod names are invalid or duplicated")
        }
        return named
    }
}
