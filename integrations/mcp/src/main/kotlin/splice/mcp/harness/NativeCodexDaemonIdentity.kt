package splice.mcp.harness

import kotlinx.serialization.SerializationException
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import splice.core.util.HandledFailures
import splice.core.util.JsonScalars
import splice.storage.process.LinuxProc
import java.io.IOException
import java.nio.file.Files
import java.nio.file.LinkOption
import java.nio.file.Path

// why: Codex's daemon.pid is process metadata, not an unbounded input file.
private const val CODEX_DAEMON_METADATA_LIMIT_BYTES = 65_536L

public data class NativeCodexDaemonIdentity(
    public val pid: Long,
    public val bootId: String,
    public val startTicks: Long,
)

/** Reads and revalidates Codex's per-home daemon generation before its socket is trusted. */
internal class NativeCodexDaemonIdentityReader(procRoot: Path = Path.of("/proc")) {
    private val proc = LinuxProc(procRoot)

    public fun read(home: Path): NativeCodexDaemonIdentity? = try {
        readMetadata(home)
    } catch (failure: IOException) {
        HandledFailures.record("native_codex_daemon_identity.read_io", failure)
        null
    } catch (failure: SecurityException) {
        HandledFailures.record("native_codex_daemon_identity.read_security", failure)
        null
    } catch (failure: SerializationException) {
        HandledFailures.record("native_codex_daemon_identity.read_parse", failure)
        null
    }

    public fun isCurrent(identity: NativeCodexDaemonIdentity): Boolean = try {
        val bootId = proc.bootId()
        bootId == identity.bootId && proc.stat(identity.pid)?.startTicks == identity.startTicks
    } catch (failure: IOException) {
        HandledFailures.record("native_codex_daemon_identity.verify_io", failure)
        false
    } catch (failure: SecurityException) {
        HandledFailures.record("native_codex_daemon_identity.verify_security", failure)
        false
    }

    private fun readMetadata(home: Path): NativeCodexDaemonIdentity? {
        val metadata = home.toAbsolutePath().normalize()
            .resolve("app-server-daemon")
            .resolve("daemon.pid")
        return if (usableMetadata(metadata)) decode(Files.readString(metadata)) else null
    }

    private fun usableMetadata(metadata: Path): Boolean =
        Files.isRegularFile(metadata, LinkOption.NOFOLLOW_LINKS) &&
            Files.size(metadata) <= CODEX_DAEMON_METADATA_LIMIT_BYTES

    private fun decode(text: String): NativeCodexDaemonIdentity? =
        (Json.parseToJsonElement(text) as? JsonObject)?.let(::identity)

    private fun identity(root: JsonObject): NativeCodexDaemonIdentity? {
        val pid = JsonScalars.long(root, "pid")?.takeIf { it > 0L }
        val process = root["processIdentity"] as? JsonObject
        val bootId = process?.let { JsonScalars.str(it, "bootId") }?.takeIf(String::isNotBlank)
        val startTicks = process?.let { JsonScalars.long(it, "startTicks") }?.takeIf { it > 0L }
        return completeIdentity(pid, bootId, startTicks)
    }

    private fun completeIdentity(
        pid: Long?,
        bootId: String?,
        startTicks: Long?,
    ): NativeCodexDaemonIdentity? = when {
        pid == null -> null
        bootId == null -> null
        startTicks == null -> null
        else -> NativeCodexDaemonIdentity(pid, bootId, startTicks)
    }
}
