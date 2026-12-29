// NEW: V4-220 item 4 (2026-09-25) — `splice upgrade` started from the console.
//
// IT CANNOT RUN INSIDE THE DAEMON: it replaces the daemon's own jar and restarts it. So it runs in its
// own transient user scope (UpgradeRunLauncher: `systemd-run --user --scope`), outside the daemon's
// cgroup, and outlives the restart it performs: the user unit's restart where one runs this install,
// the restart verb's stop and cold start otherwise, exactly as `splice upgrade` in a terminal.
//
// WHAT THE CONSOLE POLLS IS ON DISK, not in the daemon's memory. A run's directory holds its argv, its
// output, the pid of the shell that runs it and, once it ends, its exit code, so the daemon that comes
// back on the new jar reports the run the old one started.
//
// THE CONSOLE NEVER SENDS --now. The run waits for every turn, then, before the stop, holds new compactions
// and waits for each one already running, up to the daemon's turn cap (UpgradeDaemon.restart, CompactionWait).
// A compaction that arrives during that wait is held at admission, and the stop's drain sends its client's
// retry to the new daemon, so an upgrade from the console cuts no compaction it could have waited for.
package splice.lifecycle.upgrade

import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonArray
import splice.core.json.SpliceJson
import splice.core.terminal.ANSWER_NEEDED_EXIT
import splice.core.util.EnvReader
import splice.core.util.JsonScalars
import splice.lifecycle.LastLines
import splice.lifecycle.release.ReleaseDirectories
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.StandardCopyOption
import java.util.UUID
import java.util.concurrent.locks.ReentrantLock
import kotlin.concurrent.withLock

internal const val RUN_FILE = "run.json"
internal const val RUN_OUTPUT = "output.log"
internal const val RUN_PID = "pid"
internal const val RUN_EXIT = "exit"

// why: a run the shell has not yet written its pid for is still starting; the launcher waits a few
// seconds for that pid, and a shell that has not written it in this long never started.
private const val START_GRACE_MS = 30_000L

// why: the system reports a process's start to the second at worst, so the shell may read as started just after its pid file.
private const val START_CLOCK_SLACK_MS = 2_000L

// why: the console shows the run's progress, not its archive: the upgrade prints a few dozen lines, and
// this bounds a run that printed far more (a doctor report) without cutting a normal one.
private const val OUTPUT_LINES = 200

// why: the newest runs are kept for the console and the operator to read after the fact; older ones go.
private const val KEPT_RUNS = 5
private val ANSI = Regex("\u001B\\[[0-9;]*m")

/** What the console asked for: a release (latest when [to] is null), or the previous one. [auto] is the daemon updater's
 *  run instead (UpgradeAuto), which names its release and checks it against the release sums only. */
public data class UpgradeRequest(
    val to: String?,
    val rollback: Boolean,
    val auto: Boolean = false,
    val option: UpgradeOption? = null,
)

/** Where a run stands, read off its directory. */
public enum class UpgradeRunState(public val wire: String) {
    RUNNING("running"),
    SUCCEEDED("succeeded"),
    FAILED("failed"),

    /** The shell that ran it is gone and left no exit code: killed, or the machine went down. */
    LOST("lost"),
}

public data class UpgradeRunView(
    val id: String,
    val args: List<String>,
    val state: UpgradeRunState,
    val output: List<String>,
    val startedAt: Long,
    val exit: Int?,
) {
    val said: String? get() {
        if (exit == null) return null
        val start = output.indexOfLast { it.startsWith("splice upgrade: ") }
        return if (start < 0) null else output.drop(start).joinToString("\n").removePrefix("splice upgrade: ")
    }

    val choice: UpgradeOption? get() {
        if (exit != ANSWER_NEEDED_EXIT) return null
        val flag = said?.lineSequence()?.firstOrNull { it.startsWith("Run: ") }?.substringAfterLast(' ')
        return UpgradeOption.entries.singleOrNull { it.flag == flag }
    }
}

public sealed class UpgradeRunStart {
    public data class Started(val run: UpgradeRunView, val joined: Boolean = false) : UpgradeRunStart()

    /** Another run is still going, or starting; nothing new was started. */
    public data object Busy : UpgradeRunStart()

    /** The request cannot mean an upgrade; [reason] is one sentence. */
    public data class Invalid(val reason: String) : UpgradeRunStart()

    /** The launcher could not start the run; [reason] says why. */
    public data class NotStarted(val reason: String) : UpgradeRunStart()
}

/** Starts `splice upgrade` with [args] out of process, its files in [dir]; null once it started, else why not. */
public fun interface UpgradeRunLauncher {
    public fun launch(dir: Path, args: List<String>): String?
}

public class UpgradeRuns(env: EnvReader, private val launcher: UpgradeRunLauncher) {
    private val layout = UpgradeLayout(env)
    private val root: Path = layout.share.resolve("upgrade-runs")
    private val json = SpliceJson.ignoreUnknown
    private val log = LastLines(OUTPUT_LINES)

    // Serialize only creation. Once the launcher returns the on-disk run is authoritative across daemon restarts.
    private val starting = ReentrantLock()
    private var lastStamp = 0L

    public fun start(request: UpgradeRequest): UpgradeRunStart {
        invalid(request)?.let { return UpgradeRunStart.Invalid(it) }
        val args = listOf("upgrade") + when {
            request.rollback -> listOf("--rollback")
            request.to != null -> listOf("--to", request.to)
            else -> emptyList()
        } + listOfNotNull("--auto".takeIf { request.auto }, request.option?.flag)
        return starting.withLock {
            val running = latest()?.takeIf { it.state == UpgradeRunState.RUNNING }
            when {
                running == null -> launch(args)
                running.args == args -> UpgradeRunStart.Started(running, joined = true)
                else -> UpgradeRunStart.Busy
            }
        }
    }

    private fun launch(args: List<String>): UpgradeRunStart {
        val started = maxOf(System.currentTimeMillis(), lastStamp + 1).also { lastStamp = it }
        val id = "%013d-%s".format(started, UUID.randomUUID().toString().take(ID_SUFFIX))
        val dir = Files.createDirectories(root.resolve(id))
        // Renamed in whole: latest() reads without the lock, and a record it could see half written would not parse.
        val written = Files.writeString(dir.resolve("$RUN_FILE.tmp"), record(id, args, started).toString())
        Files.move(written, dir.resolve(RUN_FILE), StandardCopyOption.ATOMIC_MOVE)
        val refused = launcher.launch(dir, args)
        if (refused != null) {
            layout.discard(dir)
            return UpgradeRunStart.NotStarted(refused)
        }
        prune()
        return UpgradeRunStart.Started(view(dir))
    }

    /** The newest run, or null when the console never started one. */
    public fun latest(): UpgradeRunView? = recorded().firstOrNull()?.let(::view)

    /** The runs that have their record, newest first: a start that died before writing one left only a folder. */
    private fun recorded(): List<Path> {
        if (!Files.isDirectory(root)) return emptyList()
        return Files.list(root).use { dirs -> dirs.filter { Files.isRegularFile(it.resolve(RUN_FILE)) }.toList() }
            .sortedByDescending { it.fileName.toString() }
    }

    /** A version is one normalized SemVer segment, `v` optional (UpgradeLayout.versionDir's own check,
     *  so what the console asks for is what the CLI would accept); a rollback names none. */
    private fun invalid(request: UpgradeRequest): String? {
        val to = request.to
        return when {
            request.rollback && to != null -> "A rollback returns to the previous release, so it takes no version."
            to != null && !ReleaseDirectories.isVersion(to.removePrefix("v")) ->
                "The version must be a release number like v0.4.1."
            else -> null
        }
    }

    private fun view(dir: Path): UpgradeRunView {
        val run = json.parseToJsonElement(Files.readString(dir.resolve(RUN_FILE))).jsonObject
        val started = JsonScalars.long(run, "started_at_epoch_millis") ?: 0L
        val state = state(dir, started)
        val args = (run["args"] as? JsonArray).orEmpty().mapNotNull(JsonScalars::str)
        return UpgradeRunView(dir.fileName.toString(), args, state, output(dir), started, exitCode(dir))
    }

    private fun state(dir: Path, started: Long): UpgradeRunState {
        finished(dir)?.let { return it }
        if (alive(dir, started)) return UpgradeRunState.RUNNING
        // The shell writes its exit before it exits: read again, or a run that ended between the two
        // reads would be reported lost.
        return finished(dir) ?: UpgradeRunState.LOST
    }

    private fun finished(dir: Path): UpgradeRunState? =
        exitCode(dir)?.let { if (it == 0) UpgradeRunState.SUCCEEDED else UpgradeRunState.FAILED }

    /** The shell is alive, or it has not written its pid yet and the run is still young. The shell started before it wrote
     *  its pid, so a process under that pid that started later is another one that took the number over. */
    private fun alive(dir: Path, started: Long): Boolean {
        val file = dir.resolve(RUN_PID)
        val pid = read(file)?.toLongOrNull() ?: return System.currentTimeMillis() - started < START_GRACE_MS
        val written = Files.getLastModifiedTime(file).toInstant().plusMillis(START_CLOCK_SLACK_MS)
        return ProcessHandle.of(pid).filter { it.isAlive }
            .map { shell -> shell.info().startInstant().map { it <= written }.orElse(true) }
            .orElse(false)
    }

    private fun exitCode(dir: Path): Int? = read(dir.resolve(RUN_EXIT))?.toIntOrNull()

    private fun output(dir: Path): List<String> {
        val file = dir.resolve(RUN_OUTPUT)
        if (!Files.isRegularFile(file)) return emptyList()
        return log.read(file).map { it.replace(ANSI, "") }
    }

    /** The file's trimmed text, or null while the run's shell has not written it (or wrote nothing yet). */
    private fun read(file: Path): String? =
        if (Files.isRegularFile(file)) Files.readString(file).trim().takeIf { it.isNotEmpty() } else null

    private fun record(id: String, args: List<String>, started: Long): JsonObject = buildJsonObject {
        put("id", id)
        putJsonArray("args") { args.forEach { add(JsonPrimitive(it)) } }
        put("started_at_epoch_millis", started)
    }

    /** The newest [KEPT_RUNS] stay; a run still going is never removed. */
    private fun prune() {
        recorded().drop(KEPT_RUNS).filter { view(it).state != UpgradeRunState.RUNNING }.forEach(layout::discard)
    }
}

// why: eight hex digits of a random UUID keep two ids apart where the millisecond stamp alone could not.
private const val ID_SUFFIX = 8
