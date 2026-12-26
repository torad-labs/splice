// NEW: find runnable native Claude Code installs without resolving a launch back to splice.
package splice.client.wrap

import splice.client.Keys
import splice.storage.io.PathProbe
import java.nio.file.Files
import java.nio.file.Path

internal class ClaudeInstalls(private val home: Path, private val link: Path, private val shim: Path) {
    fun valid(file: Path): Boolean {
        val path = PathProbe.resolved(file) ?: return false
        val launcher = path.fileName.toString() == "splice-launch" || path == PathProbe.resolved(shim)
        val native = !launcher && !path.startsWith(home.resolve(".local/lib/splice"))
        return native && Files.isRegularFile(path) && Files.isExecutable(path)
    }

    fun saved(): Path? {
        val target = PathProbe.linkTarget(link) ?: return null
        val binary = link.resolveSibling(target)
        val live = WrapBinaryVersions.newerBeside(binary) ?: binary.takeIf(::valid)
        return (live ?: WrapBinaryVersions.newestBeside(binary))?.takeIf(::valid)
    }

    fun found(caller: CallerPath?): List<Path> = buildList {
        saved()?.let(::add)
        WrapBinaryVersions.newestBeside(home.resolve(".local/share/claude/versions/claude"))?.let(::add)
        addAll(caller?.claudes().orEmpty())
        add(home.resolve(Keys.VANILLA_DIR).resolve("local/claude"))
        add(Path.of("/opt/homebrew/bin/claude"))
        add(Path.of("/usr/local/bin/claude"))
    }.filter(::valid).distinctBy(PathProbe::resolved)
}
