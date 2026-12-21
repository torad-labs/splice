package splice.mcp.harness

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.withContext
import splice.core.util.HandledFailures
import splice.core.util.LogSafe
import splice.core.util.LogSink
import splice.storage.config.StatePaths
import splice.storage.io.FileTightening
import splice.storage.io.SecureFile
import splice.storage.io.TopologyFileTarget
import splice.upstream.codemode.ProcessDispatchers
import java.io.Closeable
import java.io.IOException
import java.nio.charset.StandardCharsets
import java.nio.file.Files
import java.nio.file.InvalidPathException
import java.nio.file.Path
import java.time.Instant
import java.util.UUID

private const val CODEX_FILES_CLEANUP_REASON = "Codex app-server child cleanup was incomplete."

internal class NativeCodexMcpFiles(paths: StatePaths) {
    private val statePaths = paths
    private val ioDispatcher = ProcessDispatchers().io()

    public suspend fun configTarget(configFile: Path): Path =
        try {
            withContext(ioDispatcher) {
                TopologyFileTarget.of(configFile).toAbsolutePath().normalize()
            }
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (failure: IOException) {
            throw NativeCodexMcpConfigFailure("Could not read the Codex user configuration layer.", failure)
        } catch (failure: SecurityException) {
            throw NativeCodexMcpConfigFailure("Could not read the Codex user configuration layer.", failure)
        } catch (failure: InvalidPathException) {
            throw NativeCodexMcpConfigFailure("Could not read the Codex user configuration layer.", failure)
        }

    public suspend fun prepareWrite(target: Path, secure: Boolean): Boolean =
        withContext(ioDispatcher) {
            backupIfPresent(target) && ensureSecureBeforeWrite(target, secure)
        }

    public suspend fun tighten(target: Path): Boolean = withContext(ioDispatcher) { tightenOnIo(target) }

    private fun backupIfPresent(target: Path): Boolean =
        try {
            !Files.exists(target) || createBackup(target)
        } catch (failure: IOException) {
            HandledFailures.record("native_codex_mcp_files.backup_io", failure)
            false
        } catch (failure: SecurityException) {
            HandledFailures.record("native_codex_mcp_files.backup_security", failure)
            false
        }

    private fun createBackup(target: Path): Boolean {
        val bytes = Files.readAllBytes(target)
        val content = String(bytes, StandardCharsets.UTF_8)
        if (!content.toByteArray(StandardCharsets.UTF_8).contentEquals(bytes)) return false

        val backupDirectory = statePaths.stateDir.resolve("native-codex-config-backups")
        if (SecureFile.ownerOnlyDirectory(backupDirectory) != null) return false
        val backupName = "config-" + Instant.now().toEpochMilli() + "-" + UUID.randomUUID() + ".toml.bak"
        SecureFile.writeAtomic0600(backupDirectory.resolve(backupName), content)
        return true
    }

    private fun ensureSecureBeforeWrite(target: Path, secure: Boolean): Boolean =
        when {
            !secure -> true
            Files.exists(target) -> tightenOnIo(target)
            else -> createSecureConfig(target)
        }

    private fun createSecureConfig(target: Path): Boolean =
        try {
            SecureFile.writeAtomic0600(target, "")
            true
        } catch (failure: IOException) {
            HandledFailures.record("native_codex_mcp_files.create_secure_io", failure)
            false
        } catch (failure: SecurityException) {
            HandledFailures.record("native_codex_mcp_files.create_secure_security", failure)
            false
        }

    private fun tightenOnIo(target: Path): Boolean =
        try {
            SecureFile.ownerOnlyFile(target) !is FileTightening.Open
        } catch (failure: IOException) {
            HandledFailures.record("native_codex_mcp_files.tighten_io", failure)
            false
        } catch (failure: SecurityException) {
            HandledFailures.record("native_codex_mcp_files.tighten_security", failure)
            false
        }
}

internal class NativeCodexMcpOwnedProcess(private val log: LogSink) {
    public fun terminate(process: Process): Boolean =
        try {
            process.destroyForcibly()
            true
        } catch (failure: SecurityException) {
            HandledFailures.record("native_codex_mcp_process.terminate", failure)
            report("terminate")
            false
        }

    public fun close(process: Process): Boolean {
        var complete = terminate(process)
        if (!closeStream("stdout", process.inputStream)) complete = false
        if (!closeStream("stdin", process.outputStream)) complete = false
        if (!closeStream("stderr", process.errorStream)) complete = false
        return complete
    }

    private fun closeStream(name: String, stream: Closeable): Boolean =
        try {
            stream.close()
            true
        } catch (failure: IOException) {
            HandledFailures.record("native_codex_mcp_process.close_${name}_io", failure)
            report(name)
            false
        } catch (failure: SecurityException) {
            HandledFailures.record("native_codex_mcp_process.close_${name}_security", failure)
            report(name)
            false
        }

    private fun report(operation: String) {
        log("${LogSafe.str(CODEX_FILES_CLEANUP_REASON)} ${LogSafe.str(operation)} failed.")
    }
}
