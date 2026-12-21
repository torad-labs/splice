package splice.mods.sessions

import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import splice.core.util.HandledFailures
import splice.launch.LaunchNotice
import splice.storage.io.SecureFile
import java.io.IOException
import java.nio.file.Files
import java.nio.file.Path

@Serializable
public data class StoredModLaunch(
    public val launch: LaunchNotice,
    public val recordedAt: Long,
    public val processStart: String?,
    public val goneAt: Long? = null,
) {
    internal fun newest(other: StoredModLaunch): StoredModLaunch = if (other.recordedAt > recordedAt) other else this

    public fun isAlive(): Boolean = processStart != null && processStart == launch.pid?.let(ModLaunchProcess::birth)
}

internal object ModLaunchProcess {
    fun birth(pid: Long): String? = ProcessHandle.of(pid).filter { it.isAlive }
        .flatMap { it.info().startInstant() }.map { it.toString() }.orElse(null)
}

/** One owner-only record per launch so an already-running client keeps its settings after a daemon restart. */
internal class ModLaunchFiles(modsDir: Path) {
    private val dir = modsDir.resolve("launches")
    private val ownerFile = Regex("[0-9a-f-]{36}\\.json")

    fun read(): List<StoredModLaunch> {
        if (!Files.isDirectory(dir)) return emptyList()
        return Files.list(dir).use { files ->
            files.filter { ownerFile.matches(it.fileName.toString()) }.map(::readOne).toList().filterNotNull()
        }
    }

    private fun readOne(path: Path): StoredModLaunch? = try {
        Json.decodeFromString<StoredModLaunch>(Files.readString(path)).takeIf {
            path.fileName.toString() == "${it.launch.owner}.json"
        }
    } catch (failure: IOException) {
        HandledFailures.record("mods.launch_files.read_io", failure)
        null
    } catch (failure: IllegalArgumentException) {
        HandledFailures.record("mods.launch_files.read_decode", failure)
        null
    }

    fun write(record: StoredModLaunch) {
        val path = path(record)
        check(SecureFile.ownerOnlyDirectory(dir) == null) { "mod launch directory is not owner-only" }
        SecureFile.writeAtomic0600(path, Json.encodeToString(record))
    }

    fun path(record: StoredModLaunch): Path = dir.resolve("${record.launch.owner}.json")
}
