package splice.codemode

import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.launch
import splice.codemode.nativehost.NativeCallbacks
import splice.codemode.nativehost.NativeCell
import splice.codemode.nativehost.NativeCellAdmission
import splice.codemode.nativehost.NativeCellLease
import splice.codemode.nativehost.NativeFrames
import splice.codemode.nativehost.NativeNotificationReceiver
import splice.codemode.nativehost.NativePendingStart
import splice.codemode.nativehost.NativePreparedSession
import splice.codemode.nativehost.NativeRequests
import splice.codemode.nativehost.sessions.NativeLogicalCell
import splice.codemode.nativehost.sessions.NativeLogicalSessions
import splice.core.util.Cancellables
import splice.core.util.HandledFailures
import splice.core.util.JsonScalars
import splice.upstream.codemode.CodeModeManual
import splice.upstream.codemode.NativeCodeModeCell
import splice.upstream.codemode.NativeCodeModeOptions
import splice.upstream.failure.CodeModeStartException
import splice.upstream.failure.CodeModeToolException
import java.io.IOException

/** Starts one module on the host as a cell of its logical session. A start that fails before dispatch gives its
 *  admission back at once; one that fails after dispatch asks the host to abandon the operation, and never
 *  authorizes running the source again. */
internal class NativeCellStarter(
    private val scope: CoroutineScope,
    private val admission: NativeCellAdmission,
    private val sessions: NativeLogicalSessions,
) {
    suspend fun start(
        sessionKey: String,
        source: String,
        definitions: List<CodeModeManual.NestedTool>,
        options: NativeCodeModeOptions,
    ): NativeCodeModeCell {
        // A refused script must not leave an unowned native session behind.
        val lease = admission.reserve()
        var transferred = false
        var started: NativePendingStart? = null
        try {
            val prepared = beforeDispatch(sessionKey)
            val host = prepared.host
            val sessionId = prepared.sessionId
            // A failure from this point can follow execution. It must never authorize a source retry.
            val operation = host.prepare(execute = true)
            started = NativePendingStart(host, sessionId, operation)
            host.events.expect(operation.id, sessionId, lease)
            host.dispatch(
                operation,
                NativeRequests.execute(
                    sessionId,
                    source,
                    definitions,
                    options,
                ),
            )
            val accepted = NativeFrames.value(operation.response.await())
            val cellId = JsonScalars.str(accepted, "cellId") ?: throw IOException("Native host did not accept a cell")
            val notifications = options.notifications?.let {
                NativeNotificationReceiver(sessionKey, prepared.binding.publicCellId(cellId), cellId, it)
            }
            val callbacks = NativeCallbacks(host, scope, definitions, notifications)
            val raw = NativeCell(cellId, sessionId, host, scope, operation, callbacks, lease)
            return NativeLogicalCell(raw, prepared.owner, prepared.binding, cellId).also {
                transferred = true
            }
        } finally {
            if (!transferred) abandon(started, lease)
        }
    }

    private fun abandon(started: NativePendingStart?, lease: NativeCellLease) {
        if (started == null || !started.operation.wasDispatched()) {
            started?.let { it.host.discard(it.operation) }
            lease.close()
        } else {
            scope.launch {
                try {
                    HandledFailures.recordResult(
                        Cancellables.runCatchingBestEffort { release(started) },
                        "codemode.nativeCellStarter.abandon",
                    )
                } finally {
                    lease.close()
                }
            }
        }
    }

    /** No cell will read what the host sent for this one, so its events go too, once the host's side is abandoned. */
    private suspend fun release(started: NativePendingStart) {
        val accepted = NativeFrames.value(started.operation.response.await())
        try {
            started.host.send(NativeRequests.control("operation/abandon", started.operation.id))?.join()
        } finally {
            JsonScalars.str(accepted, "cellId")?.let { started.host.events.release(started.sessionId, it) }
        }
    }

    private suspend fun beforeDispatch(sessionKey: String): NativePreparedSession = try {
        val owner = sessions.session(sessionKey)
        NativePreparedSession(owner, owner.request())
    } catch (error: CodeModeToolException) {
        throw error
    } catch (error: IOException) {
        throw CodeModeStartException(error)
    }
}
