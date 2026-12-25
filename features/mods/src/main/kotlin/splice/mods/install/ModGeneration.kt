package splice.mods.install

import splice.core.util.Cancellables
import splice.core.util.HandledFailures
import splice.mods.ModFolderCheck
import java.nio.file.Files
import java.nio.file.LinkOption.NOFOLLOW_LINKS
import java.nio.file.Path
import java.nio.file.attribute.PosixFilePermissions
import kotlin.io.path.ExperimentalPathApi
import kotlin.io.path.deleteRecursively

private const val GENERATION_PREFIX = ".generation-"

/** Owned by one supervisor through the end of its last process, never published into installed/. */
internal class ModGeneration(directory: Path) : AutoCloseable {
    val root: Path = Files.createTempDirectory(directory, GENERATION_PREFIX)
    private var files = emptyMap<String, String>()

    fun seal(source: Path, project: ModProject? = null): InstalledMod {
        val manifest = ModFolderCheck(root).check().requireManifest()
        files = HashTree(root).read()
        val read = PosixFilePermissions.fromString("r--------")
        val enter = PosixFilePermissions.fromString("r-x------")
        Files.walk(root).use { tree ->
            tree.forEach {
                val permissions = if (Files.isDirectory(it, NOFOLLOW_LINKS)) enter else read
                Files.setPosixFilePermissions(it, permissions)
            }
        }
        return InstalledMod(ModRecord(manifest, source.toString()), root.parent, this, project)
    }

    fun verify(): HashVerdict = if (files == HashTree(root).read()) {
        HashVerdict.Verified
    } else {
        HashVerdict.Refused("the staged mod changed after discovery")
    }

    override fun close() = ModGenerations(root.parent).delete(root)
}

/** Every daemon's private copies of folder mods, under [directory]. */
internal class ModGenerations(val directory: Path) {
    fun all(): List<Path> {
        if (!Files.isDirectory(directory, NOFOLLOW_LINKS)) return emptyList()
        return Files.newDirectoryStream(directory, "$GENERATION_PREFIX*").use { it.toList() }
    }

    @OptIn(ExperimentalPathApi::class)
    fun delete(copy: Path) {
        Cancellables.runCatchingBestEffort {
            val privateDir = PosixFilePermissions.fromString("rwx------")
            Files.walk(copy).use { tree ->
                tree.filter { Files.isDirectory(it, NOFOLLOW_LINKS) }
                    .forEach { Files.setPosixFilePermissions(it, privateDir) }
            }
            copy.deleteRecursively()
        }.onFailure { HandledFailures.record("mods.generation.cleanup", it) }
    }
}
