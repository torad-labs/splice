// NEW: retired/renamed bundled skill cleanup (e.g., `splice-usage` -> `splice`) for upgrading installs.
package splice.launch.plugin

import java.nio.file.Files
import java.nio.file.LinkOption
import java.nio.file.Path

internal class SplicePluginRetiredSkills(private val resources: SplicePluginResources) {
    public fun anyExistsUnder(skillsRoot: Path): Boolean =
        resources.retiredSkillFiles().keys.any { name -> isManagedSkillDir(skillsRoot.resolve(name)) }

    public fun removeAllUnder(skillsRoot: Path): Boolean {
        var removedAny = false
        resources.retiredSkillFiles().forEach { (name, relPaths) ->
            if (removeDir(skillsRoot.resolve(name), relPaths)) removedAny = true
        }
        return removedAny
    }

    private fun removeDir(dir: Path, relPaths: List<String>): Boolean {
        if (!isManagedSkillDir(dir)) return false
        val removed = relPaths.count { rel -> deleteRegularFile(dir.resolve(rel)) } > 0
        deleteIfEmpty(dir.resolve(PLUGIN_REFERENCES_DIR))
        deleteIfEmpty(dir)
        return removed
    }

    private fun isManagedSkillDir(dir: Path): Boolean {
        if (Files.isSymbolicLink(dir) || !Files.isDirectory(dir, LinkOption.NOFOLLOW_LINKS)) return false
        val skillFile = dir.resolve(PLUGIN_SKILL_MD)
        return Files.isRegularFile(skillFile, LinkOption.NOFOLLOW_LINKS) &&
            SPLICE_PLUGIN_SENTINEL in Files.readString(skillFile)
    }

    private fun deleteRegularFile(file: Path): Boolean =
        Files.isRegularFile(file, LinkOption.NOFOLLOW_LINKS) && Files.deleteIfExists(file)

    private fun deleteIfEmpty(dir: Path) {
        if (!Files.isDirectory(dir, LinkOption.NOFOLLOW_LINKS)) return
        val empty = Files.list(dir).use { stream -> stream.findFirst().isEmpty }
        if (empty) Files.deleteIfExists(dir)
    }
}
