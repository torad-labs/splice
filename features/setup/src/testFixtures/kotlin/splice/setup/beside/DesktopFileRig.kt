// A home whose Desktop launcher splice laid, with stand-ins for seatd's pipe and Claude Code that write down what they
// were run with: what a session started through the launcher really gets.
package splice.setup.beside

import splice.client.desktop.DesktopAppConfig
import splice.core.util.EnvReader
import splice.desktop.record.DesktopRecords
import splice.desktop.setup.DesktopAppLibrary
import splice.desktop.setup.DesktopAppMode
import splice.desktop.setup.DesktopPrograms
import splice.desktop.testing.DesktopFixtures
import splice.sessions.peerhost.PeerMcpLaunch
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.attribute.PosixFilePermissions

public class DesktopFileRig(private val home: Path) {
    public val state: Path = home.resolve("state's files")
    public val pipe: Path = home.resolve("scratch share/seatd/fixture/seatd-pipe")
    public val launch: Path = state.resolve("desktop-launch")
    private val claude = home.resolve("Claude Code")
    public val words: List<String> = listOf(claude.toString(), "--model", "claude-antigravity--test", "a b", "")
    private val vars = mapOf(
        "HOME" to home.toString(),
        "XDG_CONFIG_HOME" to home.resolve("config").toString(),
        "SPLICE_STATE_DIR" to state.toString(),
    )
    private val env = EnvReader { vars[it] }
    public val scriptFlags: List<String> =
        listOf("--allowedTools=mcp__splice-scripts__run", "--plugin-dir=${state.resolve("splice-scripts")}")

    /** What a door session gets: the peer server and the script mod, then the words Desktop started it with. */
    public val doorWords: List<String> =
        listOf(claude.toString(), "--mcp-config=${PeerMcpLaunch(env).inlineConfig()}") + scriptFlags + words.drop(1)

    /** splice.toml as this home's splice reads it. */
    public fun configure(toml: String) {
        val file = home.resolve("config/splice/splice.toml")
        Files.createDirectories(file.parent)
        Files.writeString(file, toml)
    }

    private fun standIns() {
        for (program in listOf(pipe, claude)) {
            Files.createDirectories(program.parent)
            Files.writeString(program, "#!/bin/sh\nprintf '%s\\n' \"\$@\" > argv\nenv > environment\n")
            check(program.toFile().setExecutable(true))
        }
    }

    public fun putInBeside(port: Int) {
        standIns()
        val door = "http://127.0.0.1:$port/door"
        SideBySideDesktop(env = env, out = {}, err = {}, daemon = { false }).prepareProfile(door)
        Files.writeString(launch, "#!/bin/sh\nexec \"\$@\"\n")
        val records = DesktopRecords(state.resolve("desktop.json")) {}
        val app = DesktopAppMode(records, DesktopAppLibrary(DesktopAppConfig(env)), DesktopPrograms(state, env, pipe))
        app.refreshed(door)
    }

    public fun putIn(port: Int) {
        standIns()
        val records = DesktopRecords(state.resolve("desktop.json")) {}
        DesktopFixtures.within(home.resolve("managed-settings.json")) {
            DesktopAppMode(records, DesktopAppLibrary(DesktopAppConfig(env)), DesktopPrograms(state, env, pipe))
                .putIn("http://127.0.0.1:$port/door")
        }
        Files.writeString(state.resolve("desktop-key"), "fixture\n")
        check(PosixFilePermissions.toString(Files.getPosixFilePermissions(launch)) == "rwx------")
        check("desktop launch" !in Files.readString(launch))
    }

    public fun run(extra: Map<String, String>, extraWords: List<String> = emptyList()) {
        val process = ProcessBuilder(listOf(launch.toString()) + words + extraWords).directory(home.toFile())
            .redirectErrorStream(true).apply {
                environment().clear()
                environment().putAll(vars + ("PATH" to "/usr/bin:/bin") + extra)
            }.start()
        val output = process.inputStream.bufferedReader().readText()
        check(output.isEmpty()) { "launcher emitted output" }
        check(process.waitFor() == 0)
    }

    public fun refused(extra: Map<String, String>) {
        val child = ProcessBuilder(listOf(launch.toString()) + words).directory(home.toFile())
            .redirectErrorStream(true).apply {
                environment().clear()
                environment().putAll(vars + ("PATH" to "/usr/bin:/bin") + extra)
            }.start()
        val output = child.inputStream.bufferedReader().readText()
        check(child.waitFor() == 1)
        check("seatd is required" in output) { output }
    }

    public fun args(): List<String> = Files.readAllLines(home.resolve("argv"))
    public fun env(name: String): String = Files.readAllLines(home.resolve("environment"))
        .firstOrNull { it.startsWith("$name=") }?.substringAfter('=').orEmpty()
}
