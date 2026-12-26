// NEW: the scratch directory the install boot canary gives its candidate daemon: fresh home, config, state and
// temp directories, all removed when the check ends, so the running daemon's state, sockets and credentials are
// never touched.
package splice.app.cli

import splice.core.util.Cancellables
import splice.core.util.HandledFailures
import java.nio.file.Files
import java.nio.file.Path
import java.util.Comparator

internal class CanaryScratch(val root: Path, val port: Int) {
    val home: Path = root.resolve("home")
    val tmp: Path = root.resolve("tmp")
    val log: Path = root.resolve("boot.log")
    val configDir: Path = root.resolve("config")
    val config: Path = configDir.resolve("splice").resolve("splice.toml")
    val stateDir: Path = root.resolve("state")

    /** Where the candidate daemon records its class archive as it exits, when the check was asked for one. */
    val archive: Path = root.resolve("splice.jsa")

    init {
        listOf(
            root,
            home,
            tmp,
            configDir,
            config.parent,
            stateDir,
            root.resolve("xdg-state"),
            root.resolve("xdg-data"),
            root.resolve("xdg-cache"),
        ).forEach(Files::createDirectories)
    }

    fun delete() {
        Cancellables.runCatchingBestEffort {
            Files.walk(root).use { paths ->
                paths.sorted(Comparator.reverseOrder()).forEach { path ->
                    if (path != root) Files.deleteIfExists(path)
                }
            }
            Files.deleteIfExists(root)
        }.onFailure { HandledFailures.record("cli.boot_canary.cleanup", it) }
    }
}
