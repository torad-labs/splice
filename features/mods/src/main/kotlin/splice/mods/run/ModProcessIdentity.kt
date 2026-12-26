package splice.mods.run

import splice.core.process.LinuxProcStat
import splice.core.util.Cancellables
import splice.core.util.HandledFailures
import splice.core.util.LogSink
import splice.core.util.SafeFailureText
import splice.storage.process.ProcessRequest
import splice.storage.process.ProcessRunner
import java.io.IOException
import java.nio.file.AccessDeniedException
import java.nio.file.Files
import java.nio.file.NoSuchFileException
import java.nio.file.Path
import java.time.Instant

private const val MOD_PS_TIMEOUT_MS = 3000L // why: ps is the one external helper, and a hung one must not hold a stop
private const val PS_FIELDS = 3 // why: pid, group, state

/** A process told apart from every later user of its pid by the moment it started. */
internal data class ModIdentity(val pid: Long, val birth: Instant)

/**
 * The process group of every live process on the machine, as pid to group, or null when the table could not be read
 * whole. Null is never an answer of "nobody": a caller that cannot read the table must not conclude a group is gone.
 * Zombies are not listed: a process that has exited holds nothing.
 */
internal object ModProcessIdentity {
    fun of(handle: ProcessHandle): ModIdentity? =
        handle.info().startInstant().orElse(null)?.let { ModIdentity(handle.pid(), it) }

    fun of(pid: Long): ModIdentity? =
        ProcessHandle.of(pid).orElse(null)?.takeIf(ProcessHandle::isAlive)?.let(::of)

    fun matches(identity: ModIdentity): Boolean = of(identity.pid) == identity
}

/**
 * Reads the process table where splice can do it with certainty. Linux reads /proc. macOS asks one `ps`, bounded by
 * [MOD_PS_TIMEOUT_MS]. Every other system answers null, so a mod is refused there instead of being started with processes
 * nobody could stop. A table that does not list this very process is not whole and answers null as well.
 */
internal class ModProcessTable(
    private val osName: String = System.getProperty("os.name").orEmpty(),
    private val psPath: String = "/bin/ps",
    private val log: LogSink = LogSink {},
    private val procRoot: Path = Path.of("/proc"),
) {
    private val blanks = Regex("\\s+")

    val supported: Boolean get() = osName.startsWith("Linux") || osName.startsWith("Mac")

    fun groups(): Map<Long, Long>? {
        val read = Cancellables.runCatchingCancellable {
            when {
                osName.startsWith("Linux") -> fromProc()
                osName.startsWith("Mac") -> fromPs()
                else -> null
            }
        }.onFailure { log("[mods] cannot read the process table: ${SafeFailureText.render(it)}\n") }
        return read.getOrNull()?.takeIf { ProcessHandle.current().pid() in it }
    }

    /** `ps -o pid=,pgid=,stat=` lines to pid and group, zombies left out. */
    fun parse(text: String): Map<Long, Long> = buildMap {
        for (line in text.lineSequence()) {
            val fields = line.trim().split(blanks)
            val pid = fields.getOrNull(0)?.toLongOrNull()
            val group = fields.getOrNull(1)?.toLongOrNull()
            val zombie = fields.getOrNull(PS_FIELDS - 1)?.startsWith("Z") ?: true
            if (pid != null && group != null) {
                if (!zombie) put(pid, group)
            }
        }
    }

    private fun fromProc(): Map<Long, Long> = ProcessHandle.allProcesses().use { all ->
        buildMap { all.forEach { handle -> groupFromStat(handle.pid())?.let { put(handle.pid(), it) } } }
    }

    // A process that exits between the listing and this read, or belongs to a hidden foreign user under hidepid,
    // is left out without aborting the table scan.
    private fun groupFromStat(pid: Long): Long? {
        val statPath = procRoot.resolve("$pid/stat")
        if (!Files.exists(statPath)) return null
        return try {
            val stat = LinuxProcStat(Files.readAllBytes(statPath))
            // An unreadable group invalidates the whole table; only a known exit can be left out.
            val group = requireNotNull(stat.processGroup) { "missing process group for pid $pid" }
            group.takeUnless { stat.state == 'Z' || stat.state == 'X' }
        } catch (failure: NoSuchFileException) {
            HandledFailures.record("mods.process_table.stat_vanished", failure, log)
            null
        } catch (failure: AccessDeniedException) {
            if (pid == ProcessHandle.current().pid()) throw failure
            HandledFailures.record("mods.process_table.stat_denied", failure, log)
            null
        } catch (failure: IOException) {
            if (!Files.exists(statPath) || ProcessHandle.of(pid).map { !it.isAlive }.orElse(true)) {
                HandledFailures.record("mods.process_table.stat_vanished_esrch", failure, log)
                null
            } else {
                throw failure
            }
        }
    }

    private fun fromPs(): Map<Long, Long>? {
        val request = ProcessRequest(listOf(psPath, "-A", "-o", "pid=,pgid=,stat="), MOD_PS_TIMEOUT_MS)
        val result = ProcessRunner().run(request).exitOrThrow()
        return result?.takeIf { it.code == 0 }?.stdout?.let(::parse)
    }
}
