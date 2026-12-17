package splice.app.modes

import splice.app.mods.MOD_MANIFEST_PATH
import splice.core.util.Cancellables
import splice.core.util.HandledFailures
import java.nio.channels.Channels
import java.nio.file.Files
import java.nio.file.LinkOption.NOFOLLOW_LINKS
import java.nio.file.Path
import java.nio.file.SecureDirectoryStream
import java.nio.file.StandardOpenOption.READ

// Bound a project's snapshot, including dependency trees, before any worker sees it.
private const val SOURCE_LIMIT = 8 * 1024 * 1024

// why: bound the number of filesystem entries visited even for empty files.
private const val PROJECT_ENTRY_LIMIT = 512

// why: keep secure directory descriptors and recursion bounded on deeply nested sources.
private const val DEPTH_LIMIT = 16
internal const val PROJECT_JAR = "mode.jar"

/** Immutable input to both validation and execution. Never bind a checkout into the sandbox.
 *  Open names relative to directory handles so a concurrent checkout cannot substitute a symlink. */
internal class ProjectSource(val files: Map<Path, ByteArray>, val jar: Boolean) {
    fun same(other: ProjectSource): Boolean = jar == other.jar && files.size == other.files.size &&
        files.all { (path, bytes) -> bytes.contentEquals(other.files[path]) }
}

internal class ProjectSources {
    private var remaining = SOURCE_LIMIT
    private var count = PROJECT_ENTRY_LIMIT

    fun read(folder: Path, identity: String): Map<Path, ProjectSource?> {
        val root = folder.parent.parent
        require(root == root.toRealPath())
        return Files.newDirectoryStream(root).use { directory ->
            require(directory is SecureDirectoryStream<Path>)
            require(ProjectDirectory.identity(directory) == identity)
            directory.newDirectoryStream(folder.parent.fileName, NOFOLLOW_LINKS).use { parent ->
                parent.newDirectoryStream(folder.fileName, NOFOLLOW_LINKS).use { tree ->
                    val entries = tree.asSequence().filterNot { it.fileName.toString().startsWith(".") }
                    entries.take(DEPTH_LIMIT).associateWith { path ->
                        Cancellables.runCatchingBestEffort { source(tree, folder, path.fileName) }
                            .onFailure { HandledFailures.record("project_mods.source", it) }.getOrNull()
                    }
                }
            }
        }
    }

    private fun source(parent: SecureDirectoryStream<Path>, parentPath: Path, name: Path): ProjectSource {
        val files = mutableMapOf<Path, ByteArray>()
        val jar = name.toString().endsWith(".jar")
        if (jar) {
            files[Path.of(PROJECT_JAR)] = bytes(parent, name, parentPath.resolve(name))
        } else {
            parent.newDirectoryStream(name, NOFOLLOW_LINKS).use { copy(it, Path.of(""), files) }
            require(Path.of(MOD_MANIFEST_PATH) in files)
        }
        return ProjectSource(files, jar)
    }

    private fun copy(parent: SecureDirectoryStream<Path>, at: Path, files: MutableMap<Path, ByteArray>) {
        require(at.nameCount <= DEPTH_LIMIT)
        for (entry in parent) {
            val name = entry.fileName
            val relative = at.resolve(name)
            if (Files.isDirectory(entry, NOFOLLOW_LINKS)) {
                require(--count >= 0)
                parent.newDirectoryStream(name, NOFOLLOW_LINKS).use { copy(it, relative, files) }
            } else {
                files[relative] = bytes(parent, name, entry)
            }
        }
    }

    private fun bytes(parent: SecureDirectoryStream<Path>, name: Path, path: Path): ByteArray {
        require(--count >= 0 && Files.isRegularFile(path, NOFOLLOW_LINKS))
        require(Files.getAttribute(path, "unix:nlink", NOFOLLOW_LINKS) == 1)
        return parent.newByteChannel(name, setOf(READ, NOFOLLOW_LINKS)).use {
            val data = Channels.newInputStream(it).readNBytes(remaining + 1)
            remaining -= data.size
            require(remaining >= 0)
            data
        }
    }
}
