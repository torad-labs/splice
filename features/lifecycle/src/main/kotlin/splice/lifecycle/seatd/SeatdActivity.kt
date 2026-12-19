package splice.lifecycle.seatd

import splice.core.util.HandledFailures
import splice.lifecycle.process.ProcessOutcome
import splice.lifecycle.process.ProcessRequest
import splice.lifecycle.process.ProcessRunner
import splice.lifecycle.process.ProcessStderr
import java.io.IOException
import java.nio.file.Files
import java.nio.file.NoSuchFileException
import java.nio.file.Path
import java.util.concurrent.TimeUnit

// why: local text mappings answer quickly; a stuck mount must not hold the install lock indefinitely.
private const val SEATD_LSOF_SECONDS = 5L

internal enum class SeatdUse { IN_USE, UNUSED, UNKNOWN }

/** Look for a running executable, not an open launcher script or the current pin. */
internal class SeatdActivity(
    private val platform: SeatdPlatform,
    private val root: Path,
    private val runner: ProcessRunner = ProcessRunner(),
) {
    private val linuxExecutables: List<LinuxExecutable> by lazy {
        Files.list(platform.procRoot).use { entries ->
            entries.iterator().asSequence()
                .filter { it.fileName.toString().toLongOrNull() != null }
                .mapNotNull(::executable)
                .toList()
        }
    }

    fun usage(version: Path): SeatdUse {
        val dir = root.resolve(version)
        return if (platform.linux) linuxUse(dir) else macUse(dir)
    }

    private fun linuxUse(dir: Path): SeatdUse = when {
        linuxExecutables.any { it.path?.startsWith(dir) == true } -> SeatdUse.IN_USE
        linuxExecutables.any { it.path == null } -> SeatdUse.UNKNOWN
        else -> SeatdUse.UNUSED
    }

    private fun executable(process: Path): LinuxExecutable? = try {
        Files.readSymbolicLink(process.resolve("exe")).takeIf { it.startsWith(root) }?.let(::LinuxExecutable)
    } catch (failure: NoSuchFileException) {
        // The process exited, or has no user executable.
        HandledFailures.record("seatd_activity.read_proc_exe_absent", failure)
        null
    } catch (failure: IOException) {
        // Linux can hide exe even for our own process (for example, if it is not dumpable). An identifiable
        // companion without a visible executable path could be using any of the older directories.
        HandledFailures.record("seatd_activity.read_proc_exe", failure)
        if (namesCompanion(process)) LinuxExecutable(null) else null
    }

    private fun namesCompanion(process: Path): Boolean = try {
        Files.readString(process.resolve("comm")).trimEnd() in seatdBinaryNames
    } catch (failure: IOException) {
        HandledFailures.record("seatd_activity.read_proc_comm", failure)
        false
    }

    private fun macUse(dir: Path): SeatdUse {
        val request = ProcessRequest(
            command = listOf("/usr/sbin/lsof", "-nP", "-a", "-d", "txt", "-t", "+D", dir.toString()),
            timeoutMs = TimeUnit.SECONDS.toMillis(SEATD_LSOF_SECONDS),
            stderr = ProcessStderr.MERGE_INTO_STDOUT,
        )
        return when (val outcome = runner.run(request)) {
            is ProcessOutcome.Exited -> when {
                outcome.code == 0 -> SeatdUse.IN_USE
                outcome.code == 1 && outcome.stdout.isEmpty() -> SeatdUse.UNUSED
                else -> SeatdUse.UNKNOWN
            }
            is ProcessOutcome.TimedOut -> SeatdUse.UNKNOWN
            is ProcessOutcome.Failed -> {
                HandledFailures.record("seatd_activity.mac_lsof", outcome.cause)
                SeatdUse.UNKNOWN
            }
        }
    }

    /** Null means the process is identifiable as a companion, but its executable location is not visible. */
    private data class LinuxExecutable(val path: Path?)
}
