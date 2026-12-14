package splice.provider.antigravity.skills

import splice.core.config.UserHome
import splice.core.util.EnvReader
import splice.core.util.HandledFailures
import java.io.IOException
import java.nio.file.Files
import java.nio.file.Path

internal class SkillRoots(private val cwd: Path, private val env: EnvReader) {
    fun config(): Path = namedDir("CLAUDE_CONFIG_DIR")?.let(::canonical) ?: claudeUnder(home())

    fun pluginDir(): Path? = namedDir("CLAUDE_CODE_DESKTOP_SKILLS_PLUGIN_DIR")?.let(::canonical)

    /** A git root is part of the workspace; the user's home is handled by the user sources instead. */
    fun workspace(): List<Path> {
        val home = home()
        return generateSequence(canonical(cwd)) { dir -> dir.parent.takeUnless { gitRoot(dir) } }
            .takeWhile { it != home }.toList()
    }

    private fun home(): Path = canonical(UserHome.dir(env))

    private fun canonical(path: Path): Path = SkillPaths.real(path) ?: path.toAbsolutePath().normalize()

    fun nativeUnder(dir: Path): Path = dir.resolve(AGENTS_DIR).resolve(LOCAL_SKILLS_DIR)

    /** The person's own skill folders: under [config], under home, then [plugin]. */
    fun ownSkillDirs(config: Path, plugin: SkillRoot?): List<SkillRoot> =
        listOf(config.resolve(LOCAL_SKILLS_DIR), nativeUnder(home())).map { SkillRoot(it) } + listOfNotNull(plugin)

    /** The skill folders in the order a shared name is settled, first wins: the person's own (under [config], under
     *  home, then [plugin]), then each [workspace] folder's, nearest first, which belong to the project (the
     *  repository root that ends the walk, or outside a repository the folder holding them). Personal over project
     *  is Claude Code's rule, so `/name` runs the person's copy, and it keeps a skill a toolkit links into both
     *  places: the project's copy, judged by the project's boundary, can no longer push the person's out. Which
     *  folder is the person's comes from this declaration alone, never from what a project's entry links to. */
    fun skillDirs(workspace: List<Path>, config: Path, plugin: SkillRoot?): List<SkillRoot> {
        val repository = repositoryOf(workspace)
        val project = workspace.flatMap { dir ->
            listOf(claudeUnder(dir).resolve(LOCAL_SKILLS_DIR), nativeUnder(dir))
                .map { SkillRoot(it, project = repository ?: dir) }
        }
        return ownSkillDirs(config, plugin) + project
    }

    /** The workspace's native `.agents/skills` folders, each carrying its project boundary. */
    fun nativeSkillDirs(workspace: List<Path>): List<SkillRoot> {
        val repository = repositoryOf(workspace)
        return workspace.map { dir -> SkillRoot(nativeUnder(dir), project = repository ?: dir) }
    }

    fun commandDirs(workspace: List<Path>, config: Path): List<SkillRoot> {
        val repository = repositoryOf(workspace)
        return workspace.map { dir ->
            SkillRoot(claudeUnder(dir).resolve(LOCAL_COMMANDS_DIR), project = repository ?: dir)
        } + SkillRoot(config.resolve(LOCAL_COMMANDS_DIR))
    }

    private fun repositoryOf(workspace: List<Path>): Path? = workspace.lastOrNull()?.takeIf(::gitRoot)

    // Relative values resolve against the project's working directory, not a personal installation.
    private fun namedDir(name: String): Path? = env(name)?.let(Path::of)?.takeIf { it.isAbsolute }

    private fun gitRoot(dir: Path): Boolean {
        val marker = dir.resolve(GIT_MARKER)
        return Files.isDirectory(marker) || Files.isRegularFile(marker)
    }

    private fun claudeUnder(dir: Path): Path = dir.resolve(UserHome.CLAUDE_DIR)
}

internal object SkillPaths {
    fun directory(path: Path): Path? = real(path)?.takeIf { Files.isDirectory(it) }

    fun file(path: Path): Path? = real(path)?.takeIf { Files.isRegularFile(it) }

    fun real(path: Path): Path? {
        if (!Files.exists(path)) return null
        return try {
            path.toRealPath()
        } catch (failure: IOException) {
            HandledFailures.record("antigravity.skill_paths.real", failure)
            null
        }
    }
}

internal const val LOCAL_SKILLS_DIR = "skills"
private const val AGENTS_DIR = ".agents"
private const val LOCAL_COMMANDS_DIR = "commands"
private const val GIT_MARKER = ".git"
