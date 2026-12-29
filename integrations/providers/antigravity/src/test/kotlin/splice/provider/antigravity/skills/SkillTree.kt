// A home and a repository with a work folder under [tmp], and the skill catalog of a session started there.
package splice.provider.antigravity.skills

import splice.core.util.EnvReader
import splice.core.util.LogSink
import java.nio.file.Files
import java.nio.file.Path

internal class SkillTree(private val tmp: Path) {
    val home: Path = tmp.resolve("home")

    fun work(): Path {
        val repo = Files.createDirectories(tmp.resolve("repo"))
        Files.createDirectory(repo.resolve(".git"))
        return Files.createDirectory(repo.resolve("work"))
    }

    fun catalog(work: Path, plugin: Path? = null, log: LogSink = LogSink {}): ClaudeSkillCatalog {
        val env = EnvReader { name ->
            when (name) {
                "HOME" -> home.toString()
                "CLAUDE_CODE_DESKTOP_SKILLS_PLUGIN_DIR" -> plugin?.toString()
                else -> null
            }
        }
        return ClaudeSkillCatalog(work, env, log)
    }

    fun writeSkill(folder: Path, text: String): Path = write(folder.resolve("SKILL.md"), text)

    fun write(file: Path, text: String): Path {
        Files.createDirectories(file.parent)
        return Files.writeString(file, text)
    }
}
