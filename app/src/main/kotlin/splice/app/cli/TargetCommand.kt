package splice.app.cli

import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import splice.app.daemon.CONFIG_REFUSED_EXIT
import splice.core.terminal.TerminalOutput
import splice.core.util.Cancellables
import splice.core.util.EnvReader
import splice.core.util.SafeFailureText
import splice.diagnostics.probe.LocalRowBootFindings
import splice.lifecycle.restart.RestartChecks
import splice.lifecycle.restart.RestartCommand
import splice.lifecycle.start.DaemonColdStart
import splice.lifecycle.start.LaunchTargets
import splice.modeshost.ModeBoot
import splice.storage.config.InstallPaths
import splice.storage.config.RunningJar
import java.nio.file.Files
import java.nio.file.Path

/** No starter, service discovery or interactive repair in the diagnostic path. The private line form is
 *  for POSIX sh: a decimal port, then the entire absolute path as data, not a shell assignment. */
internal class TargetCommand(
    private val env: EnvReader = EnvReader(System::getenv),
    private val out: TerminalOutput = TerminalOutput(::println),
    private val errors: TerminalOutput = TerminalOutput(System.err::println),
    private val lines: Boolean = false,
) : Command() {
    override suspend fun run(): Int = Cancellables.runCatchingCancellable { LaunchTargets(env).read() }.fold(
        onSuccess = { target ->
            if (lines) {
                out.line("${target.controlPort}\n${target.stateDir}")
            } else {
                val body = buildJsonObject {
                    put("stateDir", target.stateDir.toString())
                    put("controlPort", target.controlPort)
                }
                out.line(body.toString())
            }
            0
        },
        onFailure = {
            errors.line("splice: cannot read launch target: ${SafeFailureText.render(it)}")
            CONFIG_REFUSED_EXIT
        },
    )
}

// The wrapper waits up to 30 seconds for a managed unit to become ready unless configured otherwise.
private const val UNIT_WAIT_SECONDS = 30L

/** Called directly on the installed jar, never through a head symlink. Progress belongs to stderr. */
internal class EnsureLaunchCommand : Command() {
    override suspend fun run(): Int {
        val env = EnvReader(System::getenv)
        val errors = TerminalOutput(System.err::println)
        val jar = RunningJar { launchJar(env) }
        val unitWait = env("SPLICE_UNIT_WAIT_SECONDS")?.toLongOrNull()?.takeIf { it >= 0 } ?: UNIT_WAIT_SECONDS
        val command = RestartCommand(
            errors,
            errors,
            env,
            jar,
            coldStart = DaemonColdStart(errors, errors, env, jar, unitWaitSeconds = unitWait),
            checks = RestartChecks(ModeBoot().beside(env), LocalRowBootFindings(env)),
        )
        val target = command.ensureLaunch() ?: return 1
        println("${target.controlPort}\n${target.stateDir}")
        return 0
    }

    /** Keep the installed spelling: the symlink's sibling, not the versioned archive's, is splice-launch. */
    private fun launchJar(env: EnvReader): Path? {
        val requested = env("SPLICE_JAR")?.takeIf { it.isNotEmpty() }?.let { Path.of(it) }
        val installed = requested ?: InstallPaths(envReader = env).shareDir.resolve("splice.jar")
        val running = AdminSupport.selfJar() ?: return null
        return if (Files.exists(installed) && Files.isSameFile(installed, running)) installed else running
    }
}
