package splice.mods.install

import kotlinx.serialization.Serializable
import kotlinx.serialization.json.JsonObject
import splice.core.util.JsonScalars
import splice.mods.ModFolderCheck
import java.nio.file.Path

@Serializable
public data class ModRecord(
    public val manifest: JsonObject,
    public val source: String,
    public val linkedPath: String? = null,
    public val bunPath: String? = null,
    public val enabled: Boolean = true,
) {
    public val name: String get() = checkNotNull(JsonScalars.str(manifest, "name"))
}

/** A snapshot of one installed mod. For linked mods [root] is the author's folder. */
public class InstalledMod internal constructor(
    internal val record: ModRecord,
    private val installed: Path,
    internal val generation: ModGeneration? = null,
    /** Set for a trusted project's folder package, which only that project's sessions are served. */
    public val project: ModProject? = null,
) {
    /** The daemon's name: the manifest's, or for a project package one of its own per folder. */
    public val name: String get() = project?.key(record.name) ?: record.name

    /** The name the mod knows itself by, and the server its own tool calls name. */
    public val server: String get() = record.name
    public val manifest: JsonObject get() = record.manifest
    public val enabled: Boolean get() = record.enabled
    public val linked: Boolean get() = record.linkedPath != null
    public val source: String get() = record.source
    public val bunPath: String? get() = record.bunPath
    public val root: Path get() = generation?.root ?: record.linkedPath?.let(Path::of) ?: copy
    internal val copy: Path get() = installed.resolve(name)
    internal val hashFile: Path get() = installed.resolve("$name.sha256.json")

    public fun refreshManifest(): ModRecord {
        val declaration = ModFolderCheck(root).check().requireManifest()
        if (JsonScalars.str(declaration, "name") != server) {
            throw ModRefusal("mod.json names a different mod; reinstall it under its new name")
        }
        return record.copy(manifest = declaration)
    }

    /** Call immediately before starting a mod; only an explicit linked install skips the check. */
    internal fun verify(): HashVerdict = generation?.verify() ?: ModHashes().verify(this)
}

public data class ModInstall(public val source: Path, public val linked: Boolean, public val bunPath: String?)

public data class ModSwitch(
    public val enabled: Boolean,
    public val accept: Boolean,
    /** Capabilities the person grants the mod, beside what it has. */
    public val grant: Set<String> = emptySet(),
)
