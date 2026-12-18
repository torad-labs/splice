package splice.app.mods.install

import splice.app.mods.ModFolderCheck
import splice.core.util.Cancellables
import splice.core.util.HandledFailures
import java.nio.file.Files
import java.nio.file.LinkOption.NOFOLLOW_LINKS
import java.nio.file.Path
import java.nio.file.attribute.PosixFilePermissions
import kotlin.io.path.ExperimentalPathApi
import kotlin.io.path.deleteRecursively

/** Owned by one supervisor through the end of its last process, never published into installed/. */
internal class ModGeneration(directory: Path) : AutoCloseable {
    val root: Path = Files.createTempDirectory(directory, ".generation-")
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

    @OptIn(ExperimentalPathApi::class)
    override fun close() {
        Cancellables.runCatchingBestEffort {
            val privateDir = PosixFilePermissions.fromString("rwx------")
            Files.walk(root).use { tree ->
                tree.filter { Files.isDirectory(it, NOFOLLOW_LINKS) }
                    .forEach { Files.setPosixFilePermissions(it, privateDir) }
            }
            root.deleteRecursively()
        }.onFailure { HandledFailures.record("mods.generation.cleanup", it) }
    }
}
