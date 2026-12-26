// The exact target jar decides which settings it can read, for upgrades and rollbacks alike.
package splice.lifecycle.upgrade

import splice.core.terminal.TerminalOutput
import splice.core.topology.SwitchedOff
import splice.core.util.EnvReader
import splice.core.util.SafeFailureText
import splice.lifecycle.restart.RestartParts
import splice.storage.io.SecureFile
import splice.topology.TopologyLoader
import java.io.IOException
import java.nio.file.Files
import java.nio.file.Path
import java.util.UUID

// why: check-config reserves 3 for a file with findings. An unknown verb or a crash is not a config verdict.
private const val CONFIG_FINDINGS = 3
private const val OFF_PREFIX = "splice: off: "

// why: the interactive check-config --fix session first shipped with 0.7.0.
private const val FIX_MINOR = 7

/** The CLI wires its normal confirmation prompt only when a person can answer. */
public fun interface UpgradeConfirm {
    public operator fun invoke(question: String, default: Boolean): Boolean
}

internal class UpgradeQuestions(
    private val args: UpgradeArgs,
    private val prompt: UpgradeConfirm?,
    private val output: TerminalOutput,
) {
    val interactive: Boolean get() = prompt != null && !args.auto
    val command: String get() = args.command()

    fun approve(option: UpgradeOption, why: String, question: String): Upgraded<Unit> {
        if (!interactive && option !in args.options) {
            return Upgraded.Refused("$why\n$question\nRun: ${args.command(option)}", option)
        }
        output.line(why)
        if (option in args.options || checkNotNull(prompt)(question, false)) return Upgraded.Ok(Unit)
        return Upgraded.Refused("cancelled. The running version and settings were left alone.")
    }

    fun keep(version: String, back: String): Boolean =
        !interactive || checkNotNull(prompt)("Keep $version? No puts $back back now.", true)
}

internal class ConfigForTarget(
    private val process: UpgradeProcess,
    private val java: String,
    private val output: TerminalOutput,
    private val env: EnvReader,
    private val daemon: UpgradeDaemon,
    private val questions: UpgradeQuestions,
) {
    private val path = TopologyLoader.configPath(env).toAbsolutePath()
    private val offLine = Regex("""^(.+?)(?: \(line (\d+)\))?: (.+)$""")

    private val agreed = mutableSetOf<String>()
    private var acceptedUnchecked = false

    fun settle(jar: Path, version: String): Upgraded<ConfigChange?> {
        val command = listOf(java, "-jar", jar.toString(), "check-config")
        val result = process(command, false)
        return when (result.code) {
            0 -> Upgraded.Ok(null)
            CONFIG_FINDINGS -> resolve(command, version, result)
            else -> unchecked(version, result)
        }
    }

    private fun resolve(command: List<String>, version: String, result: UpgradeExit): Upgraded<ConfigChange?> {
        val parts = off(result.stdout)
        if (parts != null) return leaveOut(parts)
        val trial = try {
            trial(command, version, result)
        } catch (failure: IOException) {
            output.line("Could not try a copy of $path: ${SafeFailureText.render(failure)}")
            null
        }
        return trial ?: fix(command, version, result.stdout)
    }

    private fun off(said: String): List<SwitchedOff>? {
        val lines = said.lines().filter(String::isNotBlank).filterNot {
            it.startsWith("splice: warning: ") ||
                it == "splice: splice boots past these; `splice check-config --fix` offers each one's fix"
        }
        if (lines.isEmpty() || lines.any { !it.startsWith(OFF_PREFIX) }) return null
        return lines.map {
            val match = offLine.matchEntire(it.removePrefix(OFF_PREFIX)) ?: return null
            val (part, line, reason) = match.destructured
            SwitchedOff(part, reason, line.toIntOrNull(), inert = reason.startsWith("unused setting: "))
        }
    }

    private fun leaveOut(parts: List<SwitchedOff>): Upgraded<ConfigChange?> {
        val running = daemon.health()
        val losing = running?.let { RestartParts().newlyOff(parts, it.switchedOff) }.orEmpty()
        if (losing.isEmpty()) {
            parts.forEach { output.line("  ${it.text()}") }
            return Upgraded.Ok(null)
        }
        val pending = losing.filterNot { it.part in agreed }
        if (pending.isEmpty()) return Upgraded.Ok(null)
        val names = pending.joinToString("\n") { "  ${it.text()}" }
        return questions.approve(
            UpgradeOption.LEAVE_OUT_BROKEN,
            "This change would switch off parts that run now:\n$names",
            "Restart without them? To fix them first, run splice check-config --fix.",
        ).then {
            pending.mapTo(agreed) { it.part }
            Upgraded.Ok(null)
        }
    }

    private fun unchecked(version: String, result: UpgradeExit): Upgraded<ConfigChange?> {
        if (acceptedUnchecked) return Upgraded.Ok(null)
        val why = result.stdout.trim().ifEmpty { "no answer" }
        return questions.approve(
            UpgradeOption.UNCHECKED,
            "$version could not check your splice.toml (exit ${result.code}: $why). " +
                "If it does not start, Splice puts the current version back. Requests can fail in the meantime.",
            "Go on without the check?",
        ).then {
            acceptedUnchecked = true
            Upgraded.Ok(null)
        }
    }

    /** Ask the older jar about the draft, never about a half-written original. Relative paths use the same directory. */
    private fun trial(command: List<String>, version: String, result: UpgradeExit): Upgraded<ConfigChange?>? {
        val text = Files.readString(path)
        val settings = TrialSettings(text, version)
        var draft = settings.next(result.stdout) ?: return null
        val copy = path.resolveSibling(".splice-upgrade-${UUID.randomUUID()}.toml")
        try {
            val check = listOf("env", "SPLICE_CONFIG=$copy") + command
            do {
                SecureFile.writeAtomic0600(copy, draft)
                val verdict = process(check, false)
                if (verdict.code == 0) break
                if (verdict.code != CONFIG_FINDINGS) return null
                draft = settings.next(verdict.stdout) ?: return null
            } while (true)
        } finally {
            Files.deleteIfExists(copy)
        }
        return questions.approve(
            UpgradeOption.SET_ASIDE,
            settings.explanation(),
            "Set them aside and go on?",
        ).then { Upgraded.Ok(ConfigChange(path, text, draft, output)) }
    }

    private fun predatesFix(version: String): Boolean {
        val numbers = version.split('.')
        return numbers.first() == "0" && (numbers.getOrNull(1)?.toIntOrNull() ?: 0) < FIX_MINOR
    }

    private fun fix(command: List<String>, version: String, said: String): Upgraded<ConfigChange?> {
        val heading = "$version cannot start with $path:"
        if (predatesFix(version)) return Upgraded.Refused("$heading\n$said")
        if (!questions.interactive) {
            return Upgraded.Refused("$heading\n$said\nRun `${questions.command}` in a terminal to repair the file.")
        }
        output.line("$heading\n$said\nIts fix session can repair it now; the file is backed up first.")
        process(command + "--fix", true)
        val again = process(command, false)
        return when (again.code) {
            0 -> Upgraded.Ok(null).also { output.line("  $version accepts splice.toml now") }
            CONFIG_FINDINGS -> off(again.stdout)?.let(::leaveOut) ?: Upgraded.Refused("$heading\n${again.stdout}")
            else -> unchecked(version, again)
        }
    }
}
