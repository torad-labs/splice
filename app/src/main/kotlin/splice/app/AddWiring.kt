// NEW: compose `splice add` and `splice add-model` with the login flow, the wrapper linker, the daemon
// lifecycle and the terminal (LAYOUT-01). The verbs moved to features/configuration; the console
// prompter stays here, beside the stdin it reads.
package splice.app

import splice.app.auth.AddSignInSessions
import splice.app.auth.LoginSessions
import splice.app.cli.AdminSupport
import splice.app.cli.auth.LoginCommand
import splice.app.provider.local.JdkLocalHttp
import splice.configuration.add.AddConsole
import splice.configuration.add.AddDoctor
import splice.configuration.add.AddLinked
import splice.configuration.add.AddLiveResult
import splice.configuration.add.AddLiveTurn
import splice.configuration.add.AddLogin
import splice.configuration.add.AddModelsVerb
import splice.configuration.add.AddPorts
import splice.configuration.add.AddPrompter
import splice.configuration.add.AddVerb
import splice.configuration.add.DaemonRestart
import splice.configuration.add.DaemonUpProbe
import splice.configuration.add.LocalRowsAnswer
import splice.configuration.add.LocalRuntimeRows
import splice.configuration.add.WrapperInstall
import splice.core.config.InstallPaths
import splice.core.terminal.TerminalOutput
import splice.core.util.Cancellables
import splice.core.util.EnvReader
import splice.core.util.HandledFailures
import splice.core.util.LogSafe
import splice.core.util.LogSink
import splice.launch.install.InstallCommand
import splice.launch.install.InstallResult
import splice.terminal.KeyReader
import splice.terminal.MultiSelectPrompt
import splice.terminal.SelectPrompt
import splice.terminal.TerminalMode
import splice.upstream.local.LocalRuntimeProbe
import java.io.IOException
import java.nio.charset.StandardCharsets
import java.nio.file.Files
import java.nio.file.Path
import java.util.concurrent.TimeUnit

// A connection check expects one word; cap the bytes read without retaining provider output in memory.
private const val LIVE_OUTPUT_BYTES = 4096

// Allow the killed foreground check to exit without making its cleanup an unbounded wait.
private const val LIVE_EXIT_WAIT_SECONDS = 2L

// No MCP server for the check turn, in the shape Claude Code reads: since 2.1.326 a bare `{}` is refused before any
// request ("mcpServers: expected record"), which would fail the check on a head that works.
private const val EMPTY_MCP_CONFIG = """{"mcpServers":{}}"""

internal object AddWiring {

    /** [restart] is the plain `splice restart` unless a caller owns the restart itself: setup adds its
     *  ticked heads and restarts once at the end. [doctor] is the checkup the add ends on, which setup runs once
     *  itself, after its last head. */
    fun add(
        restart: DaemonRestart = DaemonRestart { LifecycleWiring.restart() },
        doctor: AddDoctor = checkup(),
    ): AddVerb = AddVerb(
        output = TerminalOutput(::println),
        errors = TerminalOutput(System.err::println),
        ports = AddPorts(
            login = AddLogin { key, provider, topology -> LoginCommand().runLoginFlow(key, provider, topology) },
            install = LinkerInstall(InstallWiring.command()),
            restart = restart,
            daemonUp = DaemonUpProbe { port -> AdminSupport.daemonUp(port) },
            prompt = ConsolePrompter(),
            liveTurn = CommandLiveTurn(),
            doctor = doctor,
        ),
        localRows = RuntimeRows(),
    )

    /** `splice doctor`, as an add ends on it. */
    fun checkup(): AddDoctor = AddDoctor { env -> DoctorWiring.command().doctor(emptyList(), env) }

    /** V4-220 item 3: `splice add` as the console runs it — its own sign-in sessions, the wrapper linked
     *  by the install verb with its lines in the daemon log, and this process's environment, the one
     *  the daemon's heads read their keys and files through. */
    fun console(log: LogSink): AddConsole {
        val lines = TerminalOutput { line -> log("[control] add: ${LogSafe.str(line)}\n") }
        return AddConsole(
            signIn = AddSignInSessions(LoginSessions(log = log)),
            install = LinkerInstall(InstallCommand(lines, lines)),
            env = EnvReader(System::getenv),
            output = lines,
            localRows = RuntimeRows(),
        )
    }

    fun addModel(): AddModelsVerb = AddModelsVerb(
        SelectPrompt(KeyReader(System.`in`), TerminalMode(), System.out),
        MultiSelectPrompt(KeyReader(System.`in`), TerminalMode(), System.out),
    )
}

/** The local runtime's answer about an add's rows, through the probe boot uses (LocalProbeInputs), so `splice add` and boot
 *  refuse the same rows: validate()'s verdicts refuse (tool support, the card ceiling only while the served window is
 *  unknown, a generic server's one listed row trusted), and the served windows are only shown. */
internal class RuntimeRows : LocalRuntimeRows {
    override fun invoke(baseUrl: String, rows: Map<String, Long?>): LocalRowsAnswer {
        val probe = LocalRuntimeProbe(baseUrl, JdkLocalHttp())
        // A runtime that is not found, or lists nothing, says so beside the add's checks.
        val runtime = probe.detect() ?: return LocalRowsAnswer(unchecked = "no local runtime answered at $baseUrl")
        val listed = probe.models(runtime, rows.keys)
            ?: return LocalRowsAnswer(unchecked = "the runtime at $baseUrl listed no models")
        val windows = rows.keys.mapNotNull { id ->
            val model = listed.firstOrNull { it.id == id } ?: listed.firstOrNull { it.id == "$id:latest" }
            model?.contextLength?.takeIf { it > 0 }?.let { id to it }
        }.toMap()
        val refused = probe.validate(rows, listed, runtime.kind).filterNot { it.ok }.associate { it.id to it.reason }
        return LocalRowsAnswer(windows, refused)
    }
}

/** V4-255: the install verb as the add's wrapper seam, for the CLI and the console alike. A refusal is the linker's own
 *  sentence, carried to the add as the reason the wrapper was not linked. */
internal class LinkerInstall(private val install: InstallCommand) : WrapperInstall {
    override fun invoke(key: String, env: EnvReader): AddLinked = when (val result = install.install(key, env)) {
        InstallResult.Linked -> AddLinked.Linked
        InstallResult.Declined -> AddLinked.NotLinked(null)
        is InstallResult.Refused -> AddLinked.NotLinked(result.sentence)
    }
}

/** Exercises the head's installed command, including client-auth and OAuth launch setup.
 *  Raw child output stays out of the add receipt because it can contain provider or login details. */
internal class CommandLiveTurn(private val timeoutMs: Long = 120_000L) : AddLiveTurn {
    override fun invoke(command: String, model: String, env: EnvReader): AddLiveResult =
        check(InstallPaths(envReader = env).binDir.resolve(command), model)

    internal fun check(wrapper: Path, model: String): AddLiveResult {
        // A private file avoids waiting on pipes inherited by background startup children.
        val output = Files.createTempFile("splice-add-check-", ".out")
        var process: Process? = null
        return try {
            process = ProcessBuilder(arguments(wrapper, model))
                .redirectOutput(output.toFile()).redirectError(ProcessBuilder.Redirect.DISCARD).start()
            process.outputStream.close()
            val problem = when {
                !process.waitFor(timeoutMs, TimeUnit.MILLISECONDS) -> {
                    process.destroyForcibly()
                    process.waitFor(LIVE_EXIT_WAIT_SECONDS, TimeUnit.SECONDS)
                    "the head did not answer before the check's time limit"
                }
                process.exitValue() != 0 ->
                    "the head's command exited ${process.exitValue()}; run splice doctor for its checks"
                !answered(output) -> "the command finished but did not return the requested answer"
                else -> null
            }
            AddLiveResult(problem == null, problem ?: "the head answered the check turn")
        } catch (failure: IOException) {
            HandledFailures.record("app.add_wiring.live_turn", failure)
            AddLiveResult(false, "the command or its answer could not be read; check its installation")
        } finally {
            // Only this check's foreground client, never the daemon it may have cold-started.
            if (process?.isAlive == true) process.destroyForcibly()
            HandledFailures.recordResult(
                Cancellables.runCatchingCleanup { Files.deleteIfExists(output) },
                "app.add_wiring.delete_live_output",
            )
        }
    }

    private fun answered(output: Path): Boolean = Files.newInputStream(output).use { stream ->
        val bytes = stream.readNBytes(LIVE_OUTPUT_BYTES + 1)
        val answer = String(bytes, StandardCharsets.UTF_8).trim()
        bytes.size <= LIVE_OUTPUT_BYTES && answer.equals("pong", ignoreCase = true)
    }

    private fun arguments(wrapper: Path, model: String): List<String> = listOf(
        wrapper.toString(), "--model", model, "-p", "Reply with the single word pong.",
        "--tools", "", "--strict-mcp-config", "--mcp-config", EMPTY_MCP_CONFIG, "--output-format", "text",
        "--no-session-persistence", "--system-prompt", "This is a connection check. Reply only to the prompt.",
    )
}

/** Answers with the operator's line on a terminal, or the default without one. */
internal class ConsolePrompter : AddPrompter {
    override fun invoke(question: String, default: String): String {
        if (System.console() == null) return default
        print("$question ${if (default.isEmpty()) "" else "[$default] "}")
        // A stdin read that fails is indistinguishable from an empty line, and both mean 'take the default' — the next
        // line states exactly that.
        val line = try {
            readlnOrNull()?.trim()
        } catch (failure: java.io.IOException) {
            HandledFailures.record("app.add_wiring.console_prompt", failure)
            null
        }
        return line?.ifEmpty { default } ?: default
    }
}
