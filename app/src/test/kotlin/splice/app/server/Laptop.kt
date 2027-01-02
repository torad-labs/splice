// The machine that joins a gateway, as the join tests share it: its own splice.toml and state folder, and the verbs its
// person runs there.
package splice.app.server

import kotlinx.coroutines.runBlocking
import splice.app.DoctorWiring
import splice.app.LifecycleWiring
import splice.app.SetupWiring
import splice.app.daemon.ConfigPreflight
import splice.core.terminal.TerminalOutput
import splice.core.testing.TestPorts
import splice.core.util.EnvReader
import splice.setup.MachineVerbs
import splice.share.command.JoinCommand
import java.io.ByteArrayOutputStream
import java.io.PrintStream
import java.nio.file.Files
import java.nio.file.Path
import kotlin.io.path.readText

private val LOCAL_ONLY = """
    [providers.local]
    dialect = "openai-chat"
    base_url = "https://local.invalid/v1"
    auth = { kind = "api-key", env = "LOCAL_KEY" }
    [[providers.local.models]]
    id = "local-1"
    context_window = 200000
""".trimIndent()

/** Another machine: its splice.toml, its state, and the verbs run there. */
internal class Laptop(private val home: Path, providers: String = LOCAL_ONLY) {
    val control: Int = TestPorts.reserve()
    val config: Path = Files.writeString(
        home.resolve("splice.toml"),
        "[daemon]\ncontrol_port = $control\n\n$providers\n",
    )
    val state: Path = home.resolve("state")
    private val vars = mapOf(
        "SPLICE_CONFIG" to "$config",
        "SPLICE_STATE_DIR" to "$state",
        "SPLICE_BIN_DIR" to "${home.resolve("bin")}",
        "SPLICE_SHARE_DIR" to "${home.resolve("share")}",
        "HOME" to "$home",
        "NO_COLOR" to "1",
    )
    private val env = EnvReader { vars[it] }

    fun join(line: String?, vararg args: String): VerbRun = ran { says ->
        runBlocking { JoinCommand(says, says, env) { LifecycleWiring.restart() }.run(args.toList()) { line } }
    }

    fun status(): String = ran { says ->
        MachineVerbs(SetupWiring(says, says).host(), env).status(LifecycleWiring.jar)
        0
    }.said

    fun doctor(): String {
        val printed = ByteArrayOutputStream()
        val saved = System.out
        System.setOut(PrintStream(printed))
        try {
            DoctorWiring.command().doctor(emptyList(), env)
        } finally {
            System.setOut(saved)
        }
        return printed.toString()
    }

    fun checkConfig(): Int = ConfigPreflight(env).check()

    fun files(): Map<Path, String> = Files.walk(home).use { all ->
        all.filter(Files::isRegularFile).toList().associateWith { it.readText() }
    }

    fun holding(text: String): List<Path> = files().filterValues { text in it }.keys.toList()

    private fun ran(verb: (TerminalOutput) -> Int): VerbRun {
        val printed = StringBuilder()
        val exit = verb(TerminalOutput { printed.appendLine(it) })
        return VerbRun(exit, printed.toString())
    }
}
