package splice.setup.auth

import splice.auth.LoginAttempt
import splice.core.terminal.TerminalOutput
import splice.core.topology.AuthKind
import splice.core.topology.AuthKindRegistry
import splice.core.util.EnvReader
import splice.core.util.HandledFailures
import splice.setup.SetupHost
import splice.topology.TopologyLoader
import splice.topology.TopologyStatePaths
import java.io.IOException
import java.nio.file.Files
import java.nio.file.Path

/** Resolves the CLI's arguments. Bare login opens Accounts; client providers use their native sign-in. */
internal class LoginCommand(
    // The flows' lines, which this verb prints to the terminal (LAYOUT-01: the flows no longer do).
    host: SetupHost,
    private val env: EnvReader,
    private val output: TerminalOutput = host.out,
    private val openConsole: ConsoleAccountsOpen = DefaultConsoleAccountsOpen(host, env),
    private val claudeCli: ClaudeCliSignIn =
        ClaudeCliSignIn(output, installation = TopologyStatePaths(env)),
    private val input: Path = Path.of("/dev/fd/0"),
) {
    private val terminal = TerminalSignIn(output, host.err, host.signIns, env)

    internal suspend fun login(
        arg: String?,
        label: String? = null,
        discard: Boolean = false,
        openBrowser: Boolean = true,
    ): Boolean {
        // Bare `splice login` opens Splice Console's Accounts page, the single place logins are managed.
        val bare = arg == null && label == null && !discard
        return if (bare) openConsole(openBrowser) else loginTarget(arg, label, discard)
    }

    private suspend fun loginTarget(arg: String?, label: String?, discard: Boolean): Boolean {
        val topology = TopologyLoader.loadOrMaterialize(TopologyLoader.configPath(env))
        val (key, provider) = LoginTargets(topology, output).resolve(arg) ?: return false
        // V4-276 + signin-e2e: a Claude provider adds an account through Claude Code's own sign-in, named [label] when
        // one is given. --discard dropped the unsaved login of a head's own Claude Code config dir, which a provider
        // does not have: an added account is removed on the console's Accounts page.
        return when {
            AuthKindRegistry.from(provider.auth.kind) != AuthKind.Client ->
                terminal.login(LoginAttempt(key, provider, label))
            discard -> false.also {
                val remove = "remove an account on the console's Accounts page"
                output.line("splice: --discard has nothing to drop on '$key'; $remove")
            }
            inputClosed() -> false.also {
                output.line("splice: Input is closed. Use a terminal or run: splice login --no-browser")
            }
            else -> claudeCli.login(key, topology, label)
        }
    }

    /** A pipe may still deliver a paste-back code. Probe the null device without consuming or waiting for input. */
    private fun inputClosed(): Boolean = try {
        Files.isSameFile(input, Path.of("/dev/null"))
    } catch (failure: IOException) {
        HandledFailures.record("cli.login.input_probe", failure)
        false
    }
}
