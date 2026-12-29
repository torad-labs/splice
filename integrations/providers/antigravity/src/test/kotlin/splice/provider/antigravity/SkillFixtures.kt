// What the two Desktop skill suites set up alike: a project that is a repository of its own, SKILL.md files, an agy
// that offers capabilities, and the skill index the new agy session was opened with.
package splice.provider.antigravity

import splice.provider.antigravity.JsonFields.obj
import splice.provider.antigravity.JsonFields.str
import java.nio.file.Files
import java.nio.file.Path

internal object SkillFixtures {
    /** A rig whose project is a repository of its own, so no folder above the test's shows up as a skill root. */
    fun rigIn(tmp: Path, name: String = "s"): AgyRig {
        val rig = AgyRig(tmp.resolve(name).also(Files::createDirectories))
        Files.createDirectories(rig.project.resolve(".git"))
        return rig
    }

    /** Writes a SKILL.md in [dir]; the skill's real folder. */
    fun skill(dir: Path, description: String, body: String, hint: String? = null): Path {
        Files.createDirectories(dir)
        val hinted = hint?.let { "\nargument-hint: \"$it\"" }.orEmpty()
        val front = "description: " + description.replace("\n", "\n  ") + hinted
        Files.writeString(dir.resolve("SKILL.md"), "---\n$front\n---\n$body\n")
        return dir.toRealPath()
    }

    fun hello(capabilities: String): String =
        """      say '{"jsonrpc":"2.0","id":'"${'$'}id"',"result":{"protocolVersion":1,""" +
            """"agentCapabilities":{$capabilities}}}'"""

    suspend fun AgyDriver.initialize() {
        control("init-1", """{"subtype":"initialize"}""")
        answer("init-1")
    }

    fun indexSent(rig: AgyRig): String =
        rig.asked("session/new").single().obj("_meta").obj("antigravity").obj("systemPrompt").str("append").orEmpty()
}
