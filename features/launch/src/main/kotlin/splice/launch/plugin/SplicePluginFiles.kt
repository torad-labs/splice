// Ownership checks, status inspection, and managed-file cleanup for the bundled Splice plugin.
package splice.launch.plugin

import splice.client.mcp.CLAUDE_PLUGIN_DIR
import splice.core.util.Cancellables
import splice.core.util.SafeFailureText
import java.nio.file.Files
import java.nio.file.LinkOption
import java.nio.file.Path

internal class SplicePluginFiles(private val resources: SplicePluginResources) {
    private val folders = SplicePluginFolders()
    private val retired = SplicePluginRetiredSkills(resources)

    public fun pluginOwnedForWrite(pluginDir: Path): Boolean = when {
        Files.isSymbolicLink(pluginDir) -> false
        !Files.exists(pluginDir, LinkOption.NOFOLLOW_LINKS) -> true
        !Files.isDirectory(pluginDir, LinkOption.NOFOLLOW_LINKS) -> false
        !folders.stayInside(pluginDir, resources.pluginManagedPaths()) -> false
        Files.isRegularFile(pluginDir.resolve(SPLICE_PLUGIN_MARKER), LinkOption.NOFOLLOW_LINKS) -> true
        else -> existingDirOwned(pluginDir)
    }

    public fun skillUserOwned(skillDir: Path, name: String): Boolean {
        val skillFile = skillDir.resolve(PLUGIN_SKILL_MD)
        return when {
            Files.isSymbolicLink(skillDir) -> true
            Files.exists(skillDir, LinkOption.NOFOLLOW_LINKS) &&
                !Files.isDirectory(skillDir, LinkOption.NOFOLLOW_LINKS) -> true
            !folders.stayInside(skillDir, resources.skillRelativeFiles(name)) -> true
            !Files.exists(skillFile, LinkOption.NOFOLLOW_LINKS) -> false
            else -> !isManagedSkillFile(skillFile)
        }
    }

    public fun pluginState(pluginDir: Path): PluginTargetState = Cancellables.runCatchingBestEffort {
        when {
            Files.isSymbolicLink(pluginDir) -> PluginTargetState.UserOwned
            !Files.exists(pluginDir, LinkOption.NOFOLLOW_LINKS) -> PluginTargetState.NotInstalled
            !pluginOwnedForWrite(pluginDir) -> PluginTargetState.UserOwned
            !anyManagedPluginFileExists(pluginDir) -> PluginTargetState.NotInstalled
            allCurrent(pluginDir, resources.pluginFiles()) &&
                !retired.anyExistsUnder(pluginDir.resolve(PLUGIN_SKILLS_DIR)) -> PluginTargetState.Installed
            else -> PluginTargetState.Outdated
        }
    }.getOrElse { PluginTargetState.Error(SafeFailureText.render(it)) }

    public fun agentSkillState(skillDir: Path, name: String): PluginTargetState = Cancellables.runCatchingBestEffort {
        val skillFile = skillDir.resolve(PLUGIN_SKILL_MD)
        when {
            Files.isSymbolicLink(skillDir) -> PluginTargetState.UserOwned
            !Files.exists(skillFile, LinkOption.NOFOLLOW_LINKS) -> PluginTargetState.NotInstalled
            skillUserOwned(skillDir, name) -> PluginTargetState.UserOwned
            allCurrent(skillDir, resources.skillFiles(name)) -> PluginTargetState.Installed
            else -> PluginTargetState.Outdated
        }
    }.getOrElse { PluginTargetState.Error(SafeFailureText.render(it)) }

    public fun allCurrent(targetDir: Path, expected: Map<String, String>): Boolean =
        expected.all { (relative, text) ->
            val path = targetDir.resolve(relative)
            Files.isRegularFile(path, LinkOption.NOFOLLOW_LINKS) && Files.readString(path) == text
        }

    public fun anyManagedPluginFileExists(pluginDir: Path): Boolean =
        resources.pluginManagedPaths().any { rel -> Files.exists(pluginDir.resolve(rel), LinkOption.NOFOLLOW_LINKS) } ||
            retired.anyExistsUnder(pluginDir.resolve(PLUGIN_SKILLS_DIR))

    public fun removeManagedPlugin(pluginDir: Path): PluginRetireResult {
        resources.pluginManagedPaths().forEach { rel ->
            val file = pluginDir.resolve(rel)
            if (Files.isRegularFile(file, LinkOption.NOFOLLOW_LINKS)) Files.deleteIfExists(file)
        }
        deleteIfEmpty(pluginDir.resolve(CLAUDE_PLUGIN_DIR))
        resources.skillNames().forEach { name ->
            val dir = pluginDir.resolve(PLUGIN_SKILLS_DIR).resolve(name)
            deleteIfEmpty(dir.resolve(PLUGIN_REFERENCES_DIR))
            deleteIfEmpty(dir)
        }
        retired.dirsUnder(pluginDir.resolve(PLUGIN_SKILLS_DIR)).forEach(retired::remove)
        deleteIfEmpty(pluginDir.resolve(PLUGIN_SKILLS_DIR))
        deleteIfEmpty(pluginDir)
        return PluginRetireResult.Removed(pluginDir)
    }

    public fun removeManagedSkill(skillDir: Path, name: String): PluginRetireResult {
        // SKILL.md, listed first, marks the folder as Splice's: it goes last, so a removal that fails is found again.
        resources.skillRelativeFiles(name).asReversed().forEach { rel ->
            val file = skillDir.resolve(rel)
            if (Files.isRegularFile(file, LinkOption.NOFOLLOW_LINKS)) Files.deleteIfExists(file)
        }
        deleteIfEmpty(skillDir.resolve(PLUGIN_REFERENCES_DIR))
        deleteIfEmpty(skillDir)
        return PluginRetireResult.Removed(skillDir)
    }

    private fun existingDirOwned(pluginDir: Path): Boolean {
        val existingSkills = existingPluginSkillFiles(pluginDir)
        val hasManifest = Files.exists(pluginDir.resolve(PLUGIN_MANIFEST_PATH), LinkOption.NOFOLLOW_LINKS)
        return when {
            existingSkills.isNotEmpty() -> existingSkills.all(::isManagedSkillFile)
            hasManifest -> false
            else -> isEmptyDir(pluginDir)
        }
    }

    private fun existingPluginSkillFiles(pluginDir: Path): List<Path> {
        val topSkill = listOf(pluginDir.resolve(PLUGIN_SKILL_MD)).filter { Files.exists(it, LinkOption.NOFOLLOW_LINKS) }
        val skillsRoot = pluginDir.resolve(PLUGIN_SKILLS_DIR)
        if (!Files.isDirectory(skillsRoot, LinkOption.NOFOLLOW_LINKS)) return topSkill
        val nested = Files.list(skillsRoot).use { entries ->
            entries.toList().map { it.resolve(PLUGIN_SKILL_MD) }.filter { Files.exists(it, LinkOption.NOFOLLOW_LINKS) }
        }
        return topSkill + nested
    }

    private fun isManagedSkillFile(file: Path): Boolean =
        Files.isRegularFile(file, LinkOption.NOFOLLOW_LINKS) && SPLICE_PLUGIN_SENTINEL in Files.readString(file)

    private fun isEmptyDir(dir: Path): Boolean =
        Files.list(dir).use { stream -> stream.findFirst().isEmpty }

    private fun deleteIfEmpty(dir: Path) {
        if (Files.isDirectory(dir, LinkOption.NOFOLLOW_LINKS) && isEmptyDir(dir)) Files.deleteIfExists(dir)
    }
}
