// The executable-held facts a doctor test answers itself (LAYOUT-01). In production app hands the
// doctor where the running jar is and how a turn reaches a local runtime (DoctorWiring); a test
// answers both, and collects what doctor prints. DoctorInstall is the machine it reads: an install under a temp folder.
package splice.diagnostics.doctor

import splice.core.SHIM_VERSION
import splice.core.terminal.TerminalOutput
import splice.core.util.EnvReader
import splice.storage.config.RunningJar
import splice.upstream.transport.LocalHttp
import java.nio.file.Files
import java.nio.file.Path

internal object DoctorTestPorts {
    /** A dev build: running from classes, no jar. */
    val noJar = RunningJar { null }

    /** Nothing answers at any local runtime's base URL — what a real probe sees with none running. */
    val silentLocal = LocalRuntimeTransport { _, _, _ -> LocalHttp { _, _, _ -> null } }

    /** Every local runtime answers through [http]. */
    fun local(http: LocalHttp) = LocalRuntimeTransport { _, _, _ -> http }

    /** The doctor, printing its report to [output] and asking local runtimes through [local]. */
    fun doctor(output: TerminalOutput = TerminalOutput { }, local: LocalRuntimeTransport = silentLocal) =
        DoctorCommand(output, TerminalOutput(System.err::println), noJar, local)

    /** Doctor's verdict on [env], asked with [args], and all it printed. */
    fun run(env: Map<String, String?>, args: List<String> = emptyList()): Pair<Boolean, String> {
        val printed = StringBuilder()
        val ok = doctor(TerminalOutput { printed.appendLine(it) }).doctor(args) { env[it] }
        return ok to printed.toString()
    }

    /** Every row doctor finds on [env], whichever section it is in. */
    fun rows(env: Map<String, String?>): List<DoctorCheck> =
        doctor().collect(EnvReader { env[it] }).sections.flatMap { it.second }

    /** Programs [names] in [dir], each answering any call with a version. */
    fun fakeBinaries(dir: Path, vararg names: String) {
        names.forEach { name ->
            val script = Files.writeString(dir.resolve(name), "#!/bin/sh\necho fake-$name 1.0\n")
            script.toFile().setExecutable(true)
        }
    }

    /** The configuration section with no local runtime answering. */
    fun configChecks() = DoctorConfigChecks(DoctorLocalRuntime(silentLocal))

    /** The probes with no jar: a dev build, as every test JVM is. */
    fun probes() = DoctorProbes(noJar)
}

/** An install under [tmp] running [toml]: splice's launcher, and the programs doctor looks for on a PATH of its own.
 *  Its daemon would listen on [port], where none does. */
internal class DoctorInstall(private val tmp: Path, toml: String, private val port: Int = 1) {
    val bin: Path = Files.createDirectories(tmp.resolve("bin"))
    private val share = Files.createDirectories(tmp.resolve("share"))
    private val shim = share.resolve("splice-launch")

    init {
        val config = Files.createDirectories(tmp.resolve("config").resolve("splice"))
        Files.writeString(config.resolve("splice.toml"), toml)
        Files.writeString(shim, "#!/usr/bin/env node\nconst SPLICE_SHIM_VERSION = \"$SHIM_VERSION\";\n")
        shim.toFile().setExecutable(true)
        DoctorTestPorts.fakeBinaries(bin, "claude", "node", "curl", "bash")
    }

    /** With `splice` and [command] linked to the launcher, as `splice install --all` leaves them. */
    fun linked(command: String): DoctorInstall = apply {
        listOf(command, "splice").forEach { Files.createSymbolicLink(bin.resolve(it), shim) }
    }

    /** Doctor's environment here. The state dir is empty and nothing listens on [port], so a daemon running on this
     *  machine is never read. */
    fun env(extra: Map<String, String?> = emptyMap()): Map<String, String?> = mapOf(
        "XDG_CONFIG_HOME" to tmp.resolve("config").toString(),
        "SPLICE_BIN_DIR" to bin.toString(),
        "SPLICE_SHARE_DIR" to share.toString(),
        "PATH" to bin.toString(),
        "CLAUDEX_STATE_DIR" to Files.createDirectories(tmp.resolve("state")).toString(),
        "SPLICE_CONTROL_PORT" to port.toString(),
    ) + extra
}

/** The splice.toml tables the tests of a head's settings share: one provider, `cloud`, and heads on it. */
internal object CloudToml {
    val provider = """
        [providers.cloud]
        dialect = "openai-chat"
        base_url = "https://openrouter.ai/api/v1"
        auth = { kind = "api-key", env = "K" }
        [[providers.cloud.models]]
        id = "m1"
        context_window = 8192
    """.trimIndent() + "\n\n"

    /** The table of a head on `cloud`, left open for the keys a test adds. */
    fun head(key: String, port: Int = 3901): String =
        "[heads.$key]\nprovider = \"cloud\"\nport = $port\n" +
            "discovery_prefix = \"claude-$key--\"\npinned_model = \"m1\"\n"
}
