package splice.codemode.nativehost

import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import splice.codemode.nativehost.grpc.NativeGrpcHostTransport
import splice.codemode.nativehost.trace.NativeTracing
import splice.core.util.JsonScalars
import splice.upstream.failure.CODE_MODE_SESSION_CLOSED_ERROR
import splice.upstream.failure.CodeModeToolException
import java.io.IOException
import java.util.UUID
import java.util.concurrent.atomic.AtomicBoolean

/** Owns one stdio connection. Host loss fails retained cells; it never silently replays accepted source. */
internal class NativeConnection(
    private val process: Process,
    scope: CoroutineScope,
    private val ioDispatcher: CoroutineDispatcher,
    private val onClosed: NativeConnectionClosed,
    val tracing: NativeTracing = NativeTracing(),
    private val diagnostics: NativeSessionDiagnostics = NativeSessionDiagnostics(),
) : AutoCloseable {
    val generation: String = UUID.randomUUID().toString()
    private val closed = AtomicBoolean()
    private val operations = NativeOperations()
    val events = NativeEvents()

    private val transport = NativeGrpcHostTransport(process, scope, ioDispatcher, this)

    init {
        transport.start()
    }

    /** The host sends no greeting, and its release and schema were checked before it started, so a connection is ready
     *  while its host still runs. What the host itself refuses, opening a session reports. */
    suspend fun handshake(): Unit = withContext(ioDispatcher) {
        if (!isAvailable()) throw CodeModeToolException(CODE_MODE_SESSION_CLOSED_ERROR)
    }

    suspend fun operation(request: JsonObject, execute: Boolean = false): NativeOperation {
        val operation = prepare(execute)
        try {
            dispatch(operation, request)
        } finally {
            if (!operation.wasDispatched()) discard(operation)
        }
        return operation
    }

    fun prepare(execute: Boolean = false): NativeOperation = operations.register(execute)

    fun discard(operation: NativeOperation) {
        operations.discard(operation)
        events.discard(operation.id)
    }

    suspend fun dispatch(operation: NativeOperation, request: JsonObject) {
        send(
            buildJsonObject {
                put("type", "operation/request")
                put("id", operation.id)
                put("request", request)
            },
            operation,
        )
    }

    suspend fun send(frame: JsonObject, operation: NativeOperation? = null): Job? =
        transport.send(frame, operation)

    suspend fun requestYield(id: Long) {
        send(NativeRequests.control("operation/yield", id))
    }

    fun cancelObservation(operation: Long) = transport.cancelObservation(operation)

    fun receive(frame: JsonObject) {
        when (JsonScalars.str(frame, "type")) {
            "operation/response" -> {
                events.accepted(frame)
                operations.deliver(frame)
            }
            "execute/initialResponse" -> operations.deliver(frame)
            "delegate/request" -> events.deliver(frame)
            "delegate/cancel" -> events.cancel(frame)
            "cell/closed" -> events.completed(frame) // Release the heap reservation while preserving pending output.
            else -> throw IOException("Unknown native code-mode host frame type")
        }
    }

    /** Loses the host. A frame or failure that arrives after [close] is the end that close asked for. */
    fun fail(cause: Throwable): Unit = end(cause)

    fun afterExit(action: Runnable) {
        transport.afterExit(action)
    }

    fun isAvailable(): Boolean = !closed.get() && transport.isAvailable()

    fun hasSession(id: String): Boolean = transport.hasSession(id)

    /** Reports a session the registry let go of unexpectedly. After [close], its end is what that close asked for. */
    fun sessionLost(sessionId: String, cause: Throwable) {
        if (closed.get()) return
        diagnostics.lost(generation, process, cause, sessionId)
    }

    /** Frees what a session held here, whether it was lost or closed on purpose. */
    fun endSession(sessionId: String, cause: Throwable): Unit =
        events.failSession(sessionId, CodeModeToolException(CODE_MODE_SESSION_CLOSED_ERROR, cause))

    override fun close(): Unit = end(null)

    /** The first end is the only one: a host [lost] to a failure is reported while it can still be read, one closed on
     *  purpose is not. */
    private fun end(lost: Throwable?) {
        if (!closed.compareAndSet(false, true)) return
        try {
            if (lost != null) diagnostics.lost(generation, process, lost)
        } finally {
            val error = CodeModeToolException(CODE_MODE_SESSION_CLOSED_ERROR, lost)
            operations.fail(error)
            events.fail(error)
            transport.close()
            tracing.invocations.close()
            onClosed.closed(this)
        }
    }
}

internal fun interface NativeConnectionClosed {
    fun closed(connection: NativeConnection)
}
