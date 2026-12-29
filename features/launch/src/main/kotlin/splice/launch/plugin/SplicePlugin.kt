// Bundled Splice Claude Code plugin and standalone agent skills: packaged in splice.jar under splice/plugin/ and laid
// into ~/.claude/skills/splice (splice@skills-dir) and ~/.agents/skills/ only where no user-authored files sit in the
// way.
package splice.launch.plugin

import splice.core.config.UserHome
import splice.core.util.Cancellables
import splice.core.util.EnvReader
import splice.core.util.SafeFailureText
import splice.storage.io.SecureFile
import java.nio.file.Files
import java.nio.file.LinkOption
import java.nio.file.Path
import java.nio.file.attribute.PosixFilePermission

/** What laying the bundled plugin or a standalone skill into one folder did. */
public sealed class PluginLayResult {
    public abstract val dir: Path

    public data class Written(override val dir: Path) : PluginLayResult()
    public data class Current(override val dir: Path) : PluginLayResult()
    public data class SkippedUserOwned(override val dir: Path) : PluginLayResult()
    public data class Failed(override val dir: Path, public val why: String) : PluginLayResult()
}

/** What retiring Splice's managed plugin or a standalone skill from one folder did. */
public sealed class PluginRetireResult {
    public abstract val dir: Path

    public data class Removed(override val dir: Path) : PluginRetireResult()
    public data class Absent(override val dir: Path) : PluginRetireResult()
    public data class SkippedUserOwned(override val dir: Path) : PluginRetireResult()
    public data class Failed(override val dir: Path, public val why: String) : PluginRetireResult()
}

/** State of one managed install target on disk. */
public sealed class PluginTargetState {
    public data object Installed : PluginTargetState()
    public data object Outdated : PluginTargetState()
    public data object NotInstalled : PluginTargetState()
    public data object UserOwned : PluginTargetState()
    public data class Error(public val why: String) : PluginTargetState()
}

/** Status snapshot for one managed target directory. */
public data class PluginTargetStatus(
    public val label: String,
    public val dir: Path,
    public val state: PluginTargetState,
)

/** Combined outcome of laying the Claude Code plugin and the standalone agent skills. */
public data class PluginDefaultsLay(
    public val plugin: PluginLayResult,
    public val agentSkills: List<PluginLayResult>,
) {
    public fun all(): List<PluginLayResult> = listOf(plugin) + agentSkills
}

/** Combined outcome of retiring the Claude Code plugin and the standalone agent skills. */
public data class PluginDefaultsRetire(
    public val plugin: PluginRetireResult,
    public val agentSkills: List<PluginRetireResult>,
) {
    public fun all(): List<PluginRetireResult> = listOf(plugin) + agentSkills
}

/** Reads, installs, inspects, and retires the bundled Splice plugin without touching user-authored files. */
public class SplicePlugin(classLoader: ClassLoader? = null) {
    private val resources = SplicePluginResources(classLoader)
    private val files = SplicePluginFiles(resources)
    private val retired = SplicePluginRetiredSkills(resources)

    /** Names of the bundled skills shipped inside the Splice plugin. */
    public fun skillNames(): List<String> = resources.skillNames()

    /** Reads one bundled skill's SKILL.md markdown, or null when [name] is not a bundled skill. */
    public fun readSkill(name: String): String? = resources.readSkill(name)

    /** Default Claude Code plugin folder: `<claudeDir>/skills/splice`. */
    public fun defaultPluginDir(env: EnvReader): Path =
        UserHome.claudeDir(env).resolve(PLUGIN_SKILLS_DIR).resolve(SPLICE_PLUGIN_NAME)

    /** Default standalone agent skills parent folder: `<home>/.agents/skills`. */
    public fun defaultAgentsSkillsDir(env: EnvReader): Path =
        UserHome.dir(env).resolve(PLUGIN_AGENTS_DIR).resolve(PLUGIN_SKILLS_DIR)

    /** Custom plugin target for `--dir <path>`: `<path>/splice`. */
    public fun customPluginDir(baseDir: Path): Path =
        baseDir.toAbsolutePath().normalize().resolve(SPLICE_PLUGIN_NAME)

    /** Lays the Claude Code plugin and the standalone agent skills into their default directories. */
    public fun layDefaults(env: EnvReader): PluginDefaultsLay = PluginDefaultsLay(
        plugin = layPlugin(defaultPluginDir(env)),
        agentSkills = layAgentSkills(defaultAgentsSkillsDir(env)),
    )

    /** Retires the Claude Code plugin and the standalone agent skills from their default directories. */
    public fun retireDefaults(env: EnvReader): PluginDefaultsRetire = PluginDefaultsRetire(
        plugin = retirePlugin(defaultPluginDir(env)),
        agentSkills = retireAgentSkills(defaultAgentsSkillsDir(env)),
    )

    /** Inspects the Claude Code plugin and each standalone agent skill in their default directories. */
    public fun statusDefaults(env: EnvReader): List<PluginTargetStatus> {
        val pluginDir = defaultPluginDir(env)
        val agentsDir = defaultAgentsSkillsDir(env)
        return listOf(PluginTargetStatus("Claude Code plugin", pluginDir, files.pluginState(pluginDir))) +
            skillNames().map { name ->
                val dir = agentsDir.resolve(name)
                PluginTargetStatus("Agent skill ($name)", dir, files.agentSkillState(dir, name))
            }
    }

    /** Lays the full Claude Code plugin tree plus `.splice-managed` into [pluginDir] and prunes retired skills. */
    public fun layPlugin(pluginDir: Path): PluginLayResult = Cancellables.runCatchingBestEffort {
        when {
            !files.pluginOwnedForWrite(pluginDir) -> PluginLayResult.SkippedUserOwned(pluginDir)
            else -> {
                val laid = writeIfNeeded(pluginDir, resources.pluginFiles())
                val cleaned = retired.dirsUnder(pluginDir.resolve(PLUGIN_SKILLS_DIR)).count(retired::remove)
                if (cleaned > 0) PluginLayResult.Written(pluginDir) else laid
            }
        }
    }.getOrElse { PluginLayResult.Failed(pluginDir, SafeFailureText.render(it)) }

    /** Retires Splice's managed plugin files and empty directories under [pluginDir]. */
    public fun retirePlugin(pluginDir: Path): PluginRetireResult = Cancellables.runCatchingBestEffort {
        when {
            Files.isSymbolicLink(pluginDir) -> PluginRetireResult.SkippedUserOwned(pluginDir)
            !Files.exists(pluginDir, LinkOption.NOFOLLOW_LINKS) -> PluginRetireResult.Absent(pluginDir)
            !files.pluginOwnedForWrite(pluginDir) -> PluginRetireResult.SkippedUserOwned(pluginDir)
            !files.anyManagedPluginFileExists(pluginDir) -> PluginRetireResult.Absent(pluginDir)
            else -> files.removeManagedPlugin(pluginDir)
        }
    }.getOrElse { PluginRetireResult.Failed(pluginDir, SafeFailureText.render(it)) }

    /** Lays all bundled standalone agent skills under [agentsSkillsDir] and cleans up retired managed skill folders. */
    public fun layAgentSkills(agentsSkillsDir: Path): List<PluginLayResult> {
        val results = skillNames().map { name ->
            val skillDir = agentsSkillsDir.resolve(name)
            Cancellables.runCatchingBestEffort {
                when {
                    files.skillUserOwned(skillDir, name) -> PluginLayResult.SkippedUserOwned(skillDir)
                    else -> writeIfNeeded(skillDir, resources.skillFiles(name))
                }
            }.getOrElse { PluginLayResult.Failed(skillDir, SafeFailureText.render(it)) }
        }
        return results + unretired(agentsSkillsDir).map { (dir, why) -> PluginLayResult.Failed(dir, why) }
    }

    /** Retires all bundled standalone agent skills (and any retired managed skills) under [agentsSkillsDir]. */
    public fun retireAgentSkills(agentsSkillsDir: Path): List<PluginRetireResult> {
        val results = skillNames().map { name ->
            val skillDir = agentsSkillsDir.resolve(name)
            Cancellables.runCatchingBestEffort {
                val skillFile = skillDir.resolve(PLUGIN_SKILL_MD)
                when {
                    Files.isSymbolicLink(skillDir) -> PluginRetireResult.SkippedUserOwned(skillDir)
                    !Files.exists(skillFile, LinkOption.NOFOLLOW_LINKS) -> PluginRetireResult.Absent(skillDir)
                    files.skillUserOwned(skillDir, name) -> PluginRetireResult.SkippedUserOwned(skillDir)
                    else -> files.removeManagedSkill(skillDir, name)
                }
            }.getOrElse { PluginRetireResult.Failed(skillDir, SafeFailureText.render(it)) }
        }
        return results + unretired(agentsSkillsDir).map { (dir, why) -> PluginRetireResult.Failed(dir, why) }
    }

    /** Removes the retired skills under [skillsRoot]; answers each one that would not go, with the reason. */
    private fun unretired(skillsRoot: Path): Map<Path, String> = buildMap {
        retired.dirsUnder(skillsRoot).forEach { dir ->
            Cancellables.runCatchingBestEffort { retired.remove(dir) }
                .onFailure { put(dir, SafeFailureText.render(it)) }
        }
    }

    private fun writeIfNeeded(targetDir: Path, expected: Map<String, String>): PluginLayResult {
        if (files.allCurrent(targetDir, expected)) return PluginLayResult.Current(targetDir)
        expected.forEach { (relative, text) ->
            SecureFile.writeAtomic(targetDir.resolve(relative), text, READABLE)
        }
        return PluginLayResult.Written(targetDir)
    }
}

private const val PLUGIN_AGENTS_DIR = ".agents"

// Non-secret documentation, plugin manifest, and type declarations, readable by agents and editors (0644).
private val READABLE = setOf(
    PosixFilePermission.OWNER_READ,
    PosixFilePermission.OWNER_WRITE,
    PosixFilePermission.GROUP_READ,
    PosixFilePermission.OTHERS_READ,
)
