package splice.mcp.harness

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.withContext
import splice.core.util.HandledFailures
import splice.core.util.LogSink
import splice.storage.io.SecureFile
import splice.upstream.codemode.ProcessDispatchers
import java.io.IOException
import java.nio.file.Path

/** Opens only a transport child owned by Splice; closing it never stops the shared native daemon. */
internal class NativeCodexMcpRpc(private val log: LogSink) {
    private val ioDispatcher = ProcessDispatchers().io()
    private val ownedProcess = NativeCodexMcpOwnedProcess(log)

    data class LaunchContext(
        public val command: List<String>,
        public val cwd: Path? = null,
        public val environment: Map<String, String> = emptyMap(),
    )

    public suspend fun connect(
        home: Path,
        launch: LaunchContext,
        initializeTimeoutMs: Long,
    ): NativeCodexMcpRpcSession? {
        val process = start(home, launch) ?: return null

        val session = NativeCodexMcpRpcSession(process, ioDispatcher, log)
        return try {
            session.initialize(initializeTimeoutMs)
            session
        } catch (cancelled: CancellationException) {
            session.close()
            throw cancelled
        } catch (failure: NativeCodexMcpRpcFailure) {
            HandledFailures.record("native_codex_mcp_rpc.initialize_rpc", failure)
            session.close()
            null
        } catch (failure: IOException) {
            HandledFailures.record("native_codex_mcp_rpc.initialize_io", failure)
            session.close()
            null
        }
    }

    private suspend fun start(home: Path, launch: LaunchContext): Process? {
        var started: Process? = null
        return try {
            withContext(NonCancellable + ioDispatcher) {
                // Codex rejects an explicit home before initialize when a fresh account has no directory yet.
                // Prepare it owner-only before the native process can write config or credentials into it.
                if (SecureFile.ownerOnlyDirectory(home) != null) return@withContext null
                ProcessBuilder(launch.command)
                    .apply {
                        launch.cwd?.let { directory(it.toFile()) }
                        environment().putAll(launch.environment)
                        environment()["CODEX_HOME"] = home.toString()
                        redirectError(ProcessBuilder.Redirect.DISCARD)
                    }
                    .start()
                    .also { started = it }
            }
        } catch (cancelled: CancellationException) {
            // A caller cancelled meanwhile never receives the child, so nobody else can end it.
            withContext(NonCancellable + ioDispatcher) { started?.let(ownedProcess::close) }
            throw cancelled
        } catch (failure: IOException) {
            HandledFailures.record("native_codex_mcp_rpc.start_io", failure)
            null
        } catch (failure: SecurityException) {
            HandledFailures.record("native_codex_mcp_rpc.start_security", failure)
            null
        }
    }
}

internal fun interface NativeCodexMcpBlockingOperation<T> {
    public operator fun invoke(): T
}

internal class NativeCodexMcpRpcFailure(public val reason: String, cause: Throwable? = null) : Exception(reason, cause)

internal fun interface NativeCodexMcpDialog<T> {
    public suspend operator fun invoke(): T
}
