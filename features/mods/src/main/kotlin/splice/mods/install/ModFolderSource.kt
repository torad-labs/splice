package splice.mods.install

import splice.mods.MOD_MANIFEST_PATH
import splice.storage.config.StatePaths
import java.nio.channels.Channels
import java.nio.file.Files
import java.nio.file.LinkOption.NOFOLLOW_LINKS
import java.nio.file.Path
import java.nio.file.SecureDirectoryStream
import java.nio.file.attribute.BasicFileAttributes
import java.nio.file.attribute.FileTime

internal data class ModEntry(val key: String?, val modified: FileTime, val size: Long, val directory: Boolean)

/** A cheap change detector. Boot and subsequent restarts verify the contents of the private snapshot. */
private class ModStamp(source: Path) : ModTree(source, ModBudget()) {
    val entries = mutableMapOf<Path, ModEntry>()

    override fun directory(relative: Path, attrs: BasicFileAttributes) = remember(relative, attrs)

    override fun file(relative: Path, path: Path, attrs: BasicFileAttributes) = remember(relative, attrs)

    private fun remember(relative: Path, attrs: BasicFileAttributes) {
        val key = attrs.fileKey()?.toString()
        entries[relative] = ModEntry(key, attrs.lastModifiedTime(), attrs.size(), attrs.isDirectory)
    }
}

internal class ModFolderSource(
    paths: StatePaths,
    private val policy: ModFolderPolicy = GlobalModFiles(paths),
    val project: ModProject? = null,
) {
    val generations = ModGenerations(paths.modsDir.toAbsolutePath().normalize().resolve("generations"))

    fun children(): List<Path> {
        if (!policy.available()) return emptyList()
        return Files.list(policy.root).use {
            it.filter { path ->
                !path.fileName.toString().startsWith(".") && Files.isDirectory(path, NOFOLLOW_LINKS)
            }.sorted().toList()
        }
    }

    fun stamp(source: Path): Map<Path, ModEntry> {
        require(policy.safe(source))
        val manifest = source.resolve(MOD_MANIFEST_PATH)
        if (!Files.isDirectory(manifest.parent, NOFOLLOW_LINKS)) return emptyMap()
        if (!Files.isRegularFile(manifest, NOFOLLOW_LINKS)) return emptyMap()
        val entries = ModStamp(source).apply { walk() }.entries
        require(entries.keys.all { policy.safe(source.resolve(it)) })
        return entries
    }

    fun stage(source: Path, expected: Map<Path, ModEntry>): InstalledMod {
        ModPrivateDir.create(generations.directory)
        val generation = ModGeneration(generations.directory)
        var accepted = false
        try {
            copy(source, generation.root, expected)
            if (stamp(source) != expected) throw ModRefusal("mod folder changed during staging")
            return generation.seal(source, project).also { accepted = true }
        } finally {
            if (!accepted) generation.close()
        }
    }

    // Open each component relative to a held directory. Renaming a parent to a symlink between
    // detection and copying must never bring an outside file into the generation.
    private fun copy(source: Path, target: Path, entries: Map<Path, ModEntry>) {
        val budget = ModBudget()
        Files.newDirectoryStream(policy.home).use { parent ->
            if (parent !is SecureDirectoryStream<Path>) {
                // macOS has no directory-handle traversal. Only for an operator-owned drop
                // folder, use the installer's no-link copy, compare every byte independently and
                // recheck the original ownership and file identities before publication.
                ModCopy(source, target).walk()
                require(HashTree(source).read() == HashTree(target).read())
                return
            }
            for ((path, entry) in entries) {
                val destination = target.resolve(path)
                if (entry.directory) {
                    Files.createDirectory(destination)
                } else {
                    budget.file(entry.size)
                    read(parent, policy.home.relativize(source).resolve(path), destination, budget)
                }
            }
        }
    }

    private fun read(dir: SecureDirectoryStream<Path>, path: Path, target: Path, budget: ModBudget) {
        if (path.nameCount == 1) {
            dir.newByteChannel(path, setOf(NOFOLLOW_LINKS)).use {
                ModFiles.write(Channels.newInputStream(it), target, budget)
            }
        } else {
            dir.newDirectoryStream(path.getName(0), NOFOLLOW_LINKS).use {
                read(it, path.subpath(1, path.nameCount), target, budget)
            }
        }
    }
}
