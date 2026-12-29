// NEW: retired/renamed bundled skill cleanup (e.g., `splice-usage` -> `splice`) for upgrading installs.
package splice.launch.plugin

import java.nio.file.Files
import java.nio.file.LinkOption
import java.nio.file.Path

internal class SplicePluginRetiredSkills(private val resources: SplicePluginResources) {
    private val folders = SplicePluginFolders()

    public fun anyExistsUnder(skillsRoot: Path): Boolean = dirsUnder(skillsRoot).any(::isManagedSkillDir)

    /** Where each retired skill would be under [skillsRoot], there or not. */
    public fun dirsUnder(skillsRoot: Path): List<Path> = resources.retiredSkillFiles().keys.map(skillsRoot::resolve)

    /** Removes the retired skill at [dir] when it is Splice's own; true when a file went. */
    public fun remove(dir: Path): Boolean {
        if (!isManagedSkillDir(dir)) return false
        val removed = relPaths(dir).count { rel -> deleteRegularFile(dir.resolve(rel)) } > 0
        deleteIfEmpty(dir.resolve(PLUGIN_REFERENCES_DIR))
        deleteIfEmpty(dir)
        return removed
    }

    private fun relPaths(dir: Path): List<String> = resources.retiredSkillFiles().getValue(dir.fileName.toString())

    private fun isManagedSkillDir(dir: Path): Boolean {
        if (!Files.isDirectory(dir, LinkOption.NOFOLLOW_LINKS) || !folders.stayInside(dir, relPaths(dir))) return false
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
