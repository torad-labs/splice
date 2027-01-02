// NEW: Jan 2, 2027. What a person granted each mod, in `mods/grants.json` beside the roster: a Splice from before the
// wall skips a roster entry with a field it does not know, so the grants are not in the roster.
package splice.mods.grant

import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import splice.core.util.Cancellables
import splice.core.util.HandledFailures
import splice.core.util.JsonScalars
import splice.core.util.SafeFailureText
import splice.mods.ModNames
import splice.mods.install.InstalledMod
import splice.mods.install.ModPrivateDir
import splice.mods.install.ModRefusal
import splice.storage.io.SecureFile
import java.nio.file.Files
import java.nio.file.Path

private const val GRANTS_FILE = "grants.json"

/** The capabilities a mod could name before the wall. Until then the list described a mod and withheld nothing. */
private val beforeTheWall = ModNames.capabilities - setOf("read-bodies", "splice-tools", "use-secrets")

/** [before] are the mods that ran here before the wall, which keep everything they had; [granted] is what a person
 *  said yes to, by mod. */
@Serializable
internal data class GrantRecord(
    val before: Set<String> = emptySet(),
    val granted: Map<String, Set<String>> = emptyMap(),
)

/** The grants of the mods whose state is in [directory]; [installed] is the roster as this Splice starts. */
internal class ModGrants(private val directory: Path, installed: List<InstalledMod>) {
    private val file = directory.resolve(GRANTS_FILE)

    /** Why the file could not be read: then each mod has what it declares, and no grant is written over the file. */
    @Volatile
    var unreadable: String? = null
        private set

    @Volatile
    private var record = read() ?: GrantRecord(
        before = installed.map(InstalledMod::name).toSet() + ranHere(),
        granted = installed.associate { key(it) to declared(it) },
    )

    /** What [mod] may do. A mod in a mods folder has what its manifest declares now, since the person put it there. */
    fun of(mod: InstalledMod): Set<String> {
        val now = record
        val own = now.granted[key(mod)]
        val declared = if (mod.generation != null || own == null) declared(mod) else emptySet()
        val kept = if (mod.name in now.before) beforeTheWall else emptySet()
        return declared + own.orEmpty() + kept
    }

    /** The person installed [mod], or accepted its files, having been shown what it declares. */
    @Synchronized
    fun accept(mod: InstalledMod) {
        if (unreadable != null) return
        val own = record.granted[key(mod)].orEmpty() + declared(mod)
        save(GrantRecord(record.before - mod.name, record.granted + (key(mod) to own)))
    }

    @Synchronized
    fun grant(mod: InstalledMod, capabilities: Set<String>) {
        val own = record.granted[key(mod)] ?: if (mod.generation == null) declared(mod) else emptySet()
        save(record.copy(granted = record.granted + (key(mod) to own + capabilities)))
    }

    @Synchronized
    fun forget(mod: InstalledMod) {
        if (unreadable != null) return
        save(GrantRecord(record.before - mod.name, record.granted - key(mod)))
    }

    /** Written before the first mod runs, so that a mod added from now on is never taken for one from before. */
    @Synchronized
    fun settle() {
        if (unreadable == null && !Files.exists(file)) save(record)
    }

    /** A project's mod is kept by its folder: the name this Splice gives it can change. */
    private fun key(mod: InstalledMod): String = mod.project?.let { "${it.root}#${mod.server}" } ?: mod.name

    private fun declared(mod: InstalledMod): Set<String> =
        (mod.manifest["capabilities"] as? JsonArray).orEmpty().map(JsonScalars::strOrEmpty).toSet()

    /** Every mod that ever ran here has a store folder. */
    private fun ranHere(): Set<String> {
        val stores = directory.resolve("data")
        if (!Files.isDirectory(stores)) return emptySet()
        return Files.list(stores).use { found -> found.map { it.fileName.toString() }.toList().toSet() }
    }

    private fun read(): GrantRecord? {
        if (!Files.exists(file)) return null
        return Cancellables.runCatchingBestEffort {
            Json.decodeFromString(GrantRecord.serializer(), Files.readString(file))
        }.getOrElse { failure ->
            HandledFailures.record("mods.grants.load", failure)
            unreadable = "could not read what was granted to mods in $file: ${SafeFailureText.render(failure)}"
            GrantRecord()
        }
    }

    private fun save(next: GrantRecord) {
        unreadable?.let { why ->
            throw ModRefusal("$why. Repair or delete that file, then grant again", ModRefusal.Kind.CONFLICT)
        }
        ModPrivateDir.create(directory)
        SecureFile.writeAtomic0600(file, Json.encodeToString(GrantRecord.serializer(), next))
        record = next
    }
}
