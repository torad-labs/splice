package splice.quality

import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import java.io.File

/** The gateway and catalog legitimately speak ACP. Code launchers cannot borrow their client or start
 * the old implicit translator. Only the explicitly named local-harness command may construct DesktopAcp. */
class GeminiCodeRouteLawTest {
    private val map = ProjectMap.fromSystemProperties()
    private val command = Regex("""["']desktop["']\s*[,+]\s*["']acp["']|\bdesktop\s+acp\b""")
    private val direct = Regex("""\b(?:DesktopAcp|AcpConnection|agyCommand)\b|--acp\b|\bagy["']?[,\s]+["']?acp\b""")
    private val bridge = Regex("""(?<!class )\bDesktopAcp\s*\(""")
    private val launcher = Regex(
        """/(?:setup/(?:pipe/|desktop/Desktop(?:Launch|GeminiPipe))|desktop/pipe/|""" +
            """(?:DesktopPrograms|GeminiShim)\.kt)""",
    )
    private val codeScripts =
        setOf("desktop-launch.sh", "desktop-code-launch.pl", "gemini-route.sh", "gemini-fallback.sh")

    @Test
    fun `no production Code launcher constructs the ACP translator`() {
        val violations = KotlinText.kotlinFiles(map).filter(::wrongBridge) + map.modules.flatMap(::wrongScripts)
        val paths = violations.map { KotlinText.rel(map, it) }
        assertTrue(paths.isEmpty(), "Use seatd-pipe --agy for Gemini Code, never ACP: $paths")

        // Also run the production shell boundary: a missing pipe must not reach the final Claude exec.
        val route = File(map.root, "features/launch/src/main/resources/gemini-route.sh")
        val launch = File(map.root, "features/desktop/src/main/resources/desktop-launch.sh")
        val script = route.readText() + "\n" + launch.readText()
        val args = listOf("/bin/sh", "-c", script, "desktop-launch", "/bin/true", "--model=claude-antigravity--neon")
        val child = ProcessBuilder(args).redirectErrorStream(true).apply {
            environment().clear()
            environment()["gemini_prefix"] = "claude-antigravity--"
            environment()["gemini_help"] = "seatd-pipe --agy"
        }.start()
        val help = child.inputStream.bufferedReader().readText()
        assertTrue(child.waitFor() != 0 && "seatd-pipe --agy" in help, "Gemini Code fell through: $help")
    }

    private fun wrongBridge(file: File): Boolean {
        val path = KotlinText.rel(map, file)
        // The local-only CLI command names itself in diagnostics and constructs the bridge.
        if (path == "features/setup/src/main/kotlin/splice/setup/acp/DesktopAcpCommand.kt") return false
        val source = KotlinText.stripComments(file.readText())
        if (command.containsMatchIn(source) || bridge.containsMatchIn(source)) return true
        return launcher.containsMatchIn(path) && direct.containsMatchIn(source)
    }

    private fun wrongScripts(module: String): List<File> {
        val resources = File(map.dir(module), "src/main/resources")
        return resources.walkTopDown().filter { it.isFile && it.extension in setOf("sh", "pl") }.filter { file ->
            val script = file.readLines().filterNot { it.trimStart().startsWith("#") }.joinToString("\n")
            val directAcp = file.name in codeScripts && direct.containsMatchIn(script)
            directAcp || command.containsMatchIn(script)
        }.toList()
    }
}
