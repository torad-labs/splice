package splice.codemode.nativehost.grpc

import com.google.protobuf.DynamicMessage
import kotlinx.serialization.json.JsonObject

/** The opaque routing token belongs to this session, even when sessions share one channel. */
internal data class NativeGrpcSession(val localId: String, val id: String, val route: String?)

internal interface NativeGrpcSessionSink {
    fun event(session: NativeGrpcSession, message: DynamicMessage)
    fun call(session: NativeGrpcSession, message: DynamicMessage)

    /** The registry has let go of a session it did not mean to close. */
    fun failed(session: NativeGrpcSession, error: Throwable)
}

internal interface NativeGrpcRunSink {
    fun emit(frame: JsonObject)

    /** Offers a session that a failure ends to no new request. It comes before the failure is reported, because whoever
     *  hears of it may ask again at once and must then get a new session. [invalidate] comes after the report, because
     *  it answers everything still waiting with "session closed" instead of what went wrong. */
    fun withdraw(session: NativeGrpcSession)

    /** Whether [session] still takes requests: it is neither lost, withdrawn nor closing. */
    fun offers(session: NativeGrpcSession): Boolean
    fun invalidate(session: NativeGrpcSession, error: Throwable)

    /** The session was closed on purpose. */
    fun closed(session: NativeGrpcSession)
    suspend fun settle(session: NativeGrpcSession, cell: String, terminated: Boolean)
}

/** A broken byte connection invalidates the process and every session using it. */
internal fun interface NativeGrpcTransportFailure {
    operator fun invoke(error: Throwable)
}

/** A failed lease or subscription invalidates only its owning session. */
internal fun interface NativeGrpcSessionFailure {
    operator fun invoke(error: Throwable)
}

/** Routes ordered session lease events without coupling them to tool subscription delivery. */
internal fun interface NativeGrpcSessionEvent {
    operator fun invoke(session: NativeGrpcSession, message: DynamicMessage)
}
