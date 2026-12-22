package splice.codemode.bridge.clientscripts

import splice.codemode.bridge.CODE_MODE_WAIT_TOOL_NAME
import splice.codemode.bridge.CodexCodeModeRegistry
import splice.codemode.bridge.catalog.CodeModeCatalogMessages
import splice.codemode.bridge.stream.CodeModeNativeInvocation
import splice.codemode.bridge.stream.CodeModeNativeInvocations
import splice.codemode.bridge.stream.CodeModeRuntimeRun
import splice.codemode.bridge.stream.native.CodeModeSearchCell
import splice.core.util.JsonScalars
import splice.upstream.codemode.CodeModeManual
import splice.upstream.codemode.NativeCodeModeCell
import splice.upstream.codemode.NativeCodeModeLifecycle
import splice.upstream.codemode.NativeCodeModeNotification
import splice.upstream.codemode.NativeCodeModeNotificationDelivery
import splice.upstream.codemode.NativeCodeModeNotifications
import splice.upstream.failure.CodeModeCapacityException
import splice.upstream.failure.CodeModeStartException
import java.io.IOException

/** Opens the engine cell a run observes: a new one for an exec, the held one for a wait. */
internal class ClientScriptEngine(private val host: CodeModeRuntimeRun, private val registry: CodexCodeModeRegistry) {
    /** Scripts still running with nobody reading them, oldest first: the next `wait` on one takes it. */
    private val held = LinkedHashMap<Pair<String, String>, ClientScriptCell>()

    /** The model's exec or wait read as the engine's own options; one written wrong fails with its own diagnostic. */
    fun read(run: ClientScriptRun): CodeModeNativeInvocation {
        val namespace = JsonScalars.str(run.call.raw, "namespace")
        val waiting = run.call.name == CODE_MODE_WAIT_TOOL_NAME
        require(namespace.isNullOrEmpty() || namespace == "functions") {
            if (waiting) "wait expects JSON arguments" else "exec expects raw JavaScript source text"
        }
        return if (waiting) {
            CodeModeNativeInvocations.wait(run.call.input)
        } else {
            CodeModeNativeInvocations.exec(run.call.input, run.turn.toolPolicy.defaultExecYieldTimeMs)
        }
    }

    /** The cell [run] reads, or null when it waits on one this process does not hold. */
    suspend fun open(run: ClientScriptRun, invocation: CodeModeNativeInvocation): ClientScriptCell? {
        val id = invocation.cellId ?: return started(run, invocation)
        return take(run.owner to id)?.also { cell ->
            cell.reader = run
            cell.update(run.turn)
        }
    }

    fun hold(run: ClientScriptRun, cell: ClientScriptCell) {
        cell.reader = null
        val engine = cell.engine ?: return
        synchronized(held) { held[run.owner to engine.cellId] = cell }
    }

    fun closeSession(owner: String) {
        synchronized(held) { held.keys.filter { it.first == owner } }.forEach { key -> take(key)?.engine?.close() }
        host.closeSession(owner)
    }

    fun clear() {
        synchronized(held) { held.clear() }
    }

    private fun take(key: Pair<String, String>): ClientScriptCell? = synchronized(held) { held.remove(key) }

    /** Gives a full pool a slot back: an idle script of the parked path, else this path's longest unread one. */
    private suspend fun freed(pool: String): Boolean {
        if (registry.evictIdleCell(pool) != null) return true
        val oldest = synchronized(held) { held.keys.firstOrNull() }?.let(::take) ?: return false
        oldest.engine?.close()
        return true
    }

    private suspend fun started(run: ClientScriptRun, invocation: CodeModeNativeInvocation): ClientScriptCell {
        val cell = ClientScriptCell(run.call.callId)
        cell.reader = run
        while (true) {
            try {
                cell.engine = start(run, invocation, cell)
                return cell
            } catch (error: CodeModeCapacityException) {
                // Nothing ran, so the same source may start once a slot is free.
                if (!freed(error.message.orEmpty())) throw error
            }
        }
    }

    private suspend fun start(
        run: ClientScriptRun,
        invocation: CodeModeNativeInvocation,
        cell: ClientScriptCell,
    ): NativeCodeModeCell {
        val native = opened()
        val policy = run.turn.toolPolicy
        val tools = run.turn.toolDefinitions
        val definitions = CodeModeCatalogMessages(policy.modelMessages).namespacePrefixes(tools).codeMode(
            CodeModeManual.prepare(tools, policy.toolDescriptionFirst),
        )
        val options = invocation.options.copy(
            toolCallId = run.call.callId,
            notifications = NativeCodeModeNotifications { notification -> notified(cell, notification) },
        )
        val source = requireNotNull(invocation.source) { "exec expects raw JavaScript source text" }
        return CodeModeSearchCell(native.startNativeSession(run.owner, source, definitions, options), run.turn)
    }

    /** Nothing has run while the engine opens, and the model is told so. */
    private fun opened(): NativeCodeModeLifecycle {
        val runtime = try {
            host.runtime()
        } catch (failure: IOException) {
            throw CodeModeStartException(failure)
        }
        return runtime as? NativeCodeModeLifecycle
            ?: throw CodeModeStartException(IOException("the script engine cannot keep a script between calls"))
    }

    private fun notified(
        cell: ClientScriptCell,
        notification: NativeCodeModeNotification,
    ): NativeCodeModeNotificationDelivery {
        val reader = cell.reader ?: return NativeCodeModeNotificationDelivery.Rejected(
            "failed to inject exec notify message for cell ${notification.cellId}: no active turn",
        )
        reader.notified(notification.text)
        return NativeCodeModeNotificationDelivery.Delivered
    }
}
