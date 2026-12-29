package splice.codemode.nativehost

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.async
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.JsonObject
import splice.codemode.nativehost.trace.NativeTraceContext
import splice.core.util.JsonScalars
import java.math.BigInteger
import java.util.concurrent.atomic.AtomicBoolean

/** Canceled waits retire before replacement; yielding the initial observation retains its cell and output. */
internal class NativeObservations(
    private val connection: NativeConnection,
    private val scope: CoroutineScope,
    private val sessionId: String,
    private val cellId: String,
    initial: NativeOperation,
) {
    private val execution = initial.id
    private val abandoned = AtomicBoolean()

    @Volatile private var current: NativeObservation? = NativeObservation(
        initial.id,
        requireNotNull(initial.initial),
        initial = true,
    )
    private var retirement: Deferred<Unit>? = null
    private var initialClaimed = false

    @Volatile private var dispatching: NativeObservationYield? = null

    /** Only responses already received before forwarding a reply can be stale. A pending observation
     *  can still return a deliberate yield_control() from the code that runs after the callback. */
    fun beforeReply() {
        current?.beforeReply()
    }

    suspend fun response(yieldTimeMs: BigInteger, preemption: NativeObservationYield? = null): NativeObservation {
        retirement?.await()
        retirement = null
        current?.let {
            if (it.initial && !initialClaimed) {
                initialClaimed = true
                // The accepted cell is owned already; observer cancellation cannot abandon its ownership handoff.
                withContext(NonCancellable) {
                    connection.send(NativeRequests.control("operation/observe", it.id))
                }
            }
            preemption?.bind(it.id)
            return it
        }
        val target = preemption ?: NativeObservationYield(connection)
        dispatching = target
        try {
            val observation = dispatchWait(yieldTimeMs)
            target.bind(observation.id)
            return observation
        } finally {
            dispatching = null
        }
    }

    private suspend fun dispatchWait(yieldTimeMs: BigInteger): NativeObservation {
        return NativeTraceContext.preserve {
            val operation = connection.prepare()
            val observation = NativeObservation(operation.id, operation.response, initial = false)
            current = observation
            try {
                connection.dispatch(operation, NativeRequests.wait(sessionId, cellId, yieldTimeMs))
            } finally {
                if (!operation.wasDispatched()) {
                    connection.discard(operation)
                    current = null
                }
            }
            observation
        }
    }

    fun consumed() {
        current = null
    }

    fun cancelled() {
        val observation = current ?: return
        if (observation.initial) {
            scope.launch { connection.send(NativeRequests.control("operation/yield", observation.id)) }
        } else if (retirement == null) {
            retirement = scope.async {
                connection.send(NativeRequests.control("operation/cancel", observation.id))
                val frame = observation.response.await()
                val result = frame["result"] as? JsonObject
                // A completed observation can win the race with cancellation. Retain that output for its caller.
                if (JsonScalars.str(result, "status") == "error" && current === observation) current = null
            }
        }
    }

    suspend fun yieldObservation() {
        dispatching?.let { return it.request() }
        current?.let { connection.send(NativeRequests.control("operation/yield", it.id)) }
    }

    suspend fun abandon() {
        if (abandoned.compareAndSet(false, true)) {
            connection.send(NativeRequests.control("operation/abandon", execution))
        }
    }
}

/** Preemption can precede registration. A late request must still name only its own observation. */
internal class NativeObservationYield(private val connection: NativeConnection) {
    private var requested = false
    private var operation: Long? = null

    suspend fun request() {
        val id = synchronized(this) {
            requested = true
            operation
        } ?: return
        send(id)
    }

    suspend fun bind(id: Long) {
        val pending = synchronized(this) {
            operation = id
            requested
        }
        if (pending) send(id)
    }

    private suspend fun send(id: Long) {
        connection.send(NativeRequests.control("operation/yield", id))
    }
}

internal class NativeObservation(
    val id: Long,
    val response: CompletableDeferred<JsonObject>,
    val initial: Boolean,
) {
    @Volatile private var precededReply = false

    fun beforeReply() {
        if (response.isCompleted) precededReply = true
    }

    fun staleAfter(callbacks: NativeCallbacks): Boolean = precededReply && !callbacks.hasPending()
}
