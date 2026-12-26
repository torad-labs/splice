// NEW: V4-365 — arm a raw CLI cold start after an unsupervised daemon has finished its own drain.
package splice.lifecycle.restart

import splice.core.util.Cancellables
import splice.core.util.EnvReader
import splice.core.util.LogSafe
import splice.core.util.LogSink
import splice.core.util.SafeFailureText
import splice.storage.io.FileTightening
import splice.storage.io.SecureFile
import splice.storage.process.ProcessContext
import splice.storage.process.ProcessRunner
import splice.storage.process.SpawnRequest
import java.nio.file.Files
import java.nio.file.Path

/** Arms a successor before a self-drain; false leaves the serving daemon untouched. */
public fun interface DaemonSuccessor {
    public fun start(): Boolean
}

/** The raw side of the CLI's cold start, reached only after this daemon exits. The shell waits for
 *  its parent's exit before invoking `splice restart --now`: that verb resolves the same config and
 *  waits for the released port and lock before spawning its own detached daemon. Starting the CLI
 *  earlier would see this daemon's /health and stop it from inside its own restart request. */
public class DetachedDaemonSuccessor(
    private val jar: Path?,
    private val install: SuccessorInstall,
    private val logs: Path,
    private val log: LogSink,
    private val parentPid: Long = ProcessHandle.current().pid(),
    private val env: EnvReader = EnvReader(System::getenv),
) : DaemonSuccessor {
    override fun start(): Boolean {
        if (jar == null || !Files.isRegularFile(jar)) {
            log("[control] restart: the running jar is not readable; leaving the daemon up\n")
            return false
        }
        if (!Files.isReadable(jar)) {
            log("[control] restart: the running jar is not readable; leaving the daemon up\n")
            return false
        }
        return Cancellables.runCatchingCancellable {
            val _ = SecureFile.ownerOnlyDirectory(logs)
            // The boot log is held owner-only before the successor appends to it, as daemon.log is.
            val bootLog = logs.resolve("daemon-boot.log")
            // Best effort: a boot log another start made meanwhile is tightened after the start below instead.
            val _ = Cancellables.runCatchingBestEffort {
                if (!Files.exists(bootLog)) SecureFile.createNew0600(bootLog, ByteArray(0))
            }
            val _ = ProcessRunner().spawn(
                SpawnRequest(
                    command = command(jar),
                    context = ProcessContext(install.home, selectors(jar)),
                    output = ProcessBuilder.Redirect.appendTo(bootLog.toFile()),
                    error = null,
                ),
            )
            // Tightened once the start has opened it, so a boot log the append had to create itself (the create above
            // failed) is held too; the successor writes nothing until this daemon has exited. One that cannot be held
            // is said, never dropped.
            (SecureFile.ownerOnlyFile(bootLog) as? FileTightening.Open)?.let { open ->
                log("[control] restart: daemon-boot.log is not owner-only (${LogSafe.str(open.why)})\n")
            }
        }.fold(
            onSuccess = { true },
            onFailure = { failure ->
                log("[control] restart: could not start successor (${LogSafe.str(SafeFailureText.render(failure))})\n")
                false
            },
        )
    }

    /** The successor runs on this daemon's own Java: the one the launcher chose need not be on PATH, and one that is
     *  there may be too old for splice or only macOS's stub. */
    internal fun command(jar: Path): List<String> = listOf(
        "sh",
        "-c",
        WAIT_FOR_EXIT,
        "sh",
        parentPid.toString(),
        jar.toString(),
        Path.of(System.getProperty("java.home"), "bin", "java").toString(),
    )

    internal fun selectors(jar: Path): Map<String, String> = buildMap {
        putAll(install.selectors())
        // Forces SupervisedStart's Raw route even if this host has a unit for another install.
        put("SPLICE_JAR", jar.toString())
        // JAVA_TOOL_OPTIONS is read by BOTH the CLI JVM and the daemon it cold-starts. Flags
        // passed only to `java -jar ... restart` would disappear in DaemonLaunch's next JVM.
        put(
            "JAVA_TOOL_OPTIONS",
            inheritedJvmOptions(
                env("JAVA_TOOL_OPTIONS").orEmpty(),
                install.home.toString(),
                System.getProperty("splice.noSystemBrowser"),
            ),
        )
    }

    /** Quote JVM arguments as data, including home paths with spaces or both quote characters.
     *  A successor inherits these same options; do not append duplicates at every restart. */
    internal fun inheritedJvmOptions(inherited: String, userHome: String, noBrowser: String?): String {
        val flags = listOfNotNull(
            "-Duser.home=${quoted(userHome)}",
            noBrowser?.let { "-Dsplice.noSystemBrowser=${quoted(it)}" },
        ).joinToString(" ")
        val existing = inherited.trim()
        return if (existing.endsWith(flags)) existing else "$existing $flags".trim()
    }

    private fun quoted(value: String): String = "\"${value.replace("\"", "\"'\"'\"")}\""
}

/** `ps` marks an orphan as Z before init reaps it. Waiting only on kill -0 hangs on that zombie. */
private const val WAIT_FOR_EXIT =
    "while kill -0 \"\$1\" 2>/dev/null; do " +
        "case \$(ps -o stat= -p \"\$1\" 2>/dev/null) in *Z*) break;; esac; " +
        "sleep 0.25; done; exec \"\$3\" -jar \"\$2\" restart --now"

/** The install the successor starts in: this daemon's home, config, state directory and bound control port. They
 *  select one install together, so the successor reads them as one answer. */
public class SuccessorInstall(
    public val home: Path,
    private val config: Path?,
    private val state: Path,
    private val controlPort: Int,
) {
    /** The environment selectors that point a cold start at this install. */
    internal fun selectors(): Map<String, String> = buildMap {
        put("HOME", home.toString())
        config?.let { put("SPLICE_CONFIG", it.toString()) }
        put("SPLICE_STATE_DIR", state.toString())
        put("SPLICE_CONTROL_PORT", controlPort.toString())
    }
}
