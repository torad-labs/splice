// NEW: raw and streaming management routes a mode may answer (modes/README.md, "The contract"). Unlike ModeRoute,
// these see the exact bounded request bytes, path segments, headers and a host service, and may answer with an
// incrementally written stream whose headers flush before the first record and whose disconnect is observable.
package splice.modes.api

import kotlinx.serialization.json.JsonElement

/** A mode that declares raw management routes. Each route sits behind the management key under its path. */
public interface ModeRawRoutes {
    public val rawRoutes: List<ModeRawRoute> get() = emptyList()
}

/** A route with [path] under `/api/`; a `{name}` segment matches and captures one non-empty path segment. */
public data class ModeRawRoute(
    val method: String,
    val path: String,
    val maxRequestBytes: Int = 1_048_576,
    val handler: ModeRawRouteHandler,
)

/** What answers a raw route. A handler that throws is answered with a 500 naming the exception's class. */
public fun interface ModeRawRouteHandler {
    public suspend fun handle(request: ModeRawRequest): ModeRawResponse
}

/** Splice-provided context for a raw request: the mode's own store and splice's host services. */
public data class ModeRawContext(val store: ModeStore, val host: ModeHost)

/** One raw request: path parameters, query parameters (the first value of each), request headers without
 *  credential headers, the exact body bytes (null when empty), and the mode's context from splice. */
public data class ModeRawRequest(
    val method: String,
    val path: String,
    val params: Map<String, String>,
    val query: Map<String, String>,
    val headers: Map<String, List<String>>,
    val body: ByteArray?,
    val context: ModeRawContext,
) {
    /** The mode's own store. */
    public val store: ModeStore get() = context.store

    /** Splice's host services. */
    public val host: ModeHost get() = context.host
}

/** The answer: JSON, exact bytes, or a streamed body. */
public sealed class ModeRawResponse {
    public data class Json(
        val status: Int,
        val body: JsonElement,
        val headers: Map<String, String> = emptyMap(),
    ) : ModeRawResponse()

    public data class Bytes(
        val status: Int,
        val bytes: ByteArray,
        val contentType: String = "application/json",
        val headers: Map<String, String> = emptyMap(),
    ) : ModeRawResponse()

    /** A streamed response: headers and [status] flush immediately; [stream] pumps records into [ModeStreamSink]. */
    public data class Stream(
        val status: Int,
        val contentType: String = "application/x-ndjson",
        val stream: ModeStream,
        val headers: Map<String, String> = emptyMap(),
    ) : ModeRawResponse()
}

/** Writes a streamed response until complete or the client disconnects. */
public fun interface ModeStream {
    public suspend fun pump(sink: ModeStreamSink, disconnect: ModeDisconnect)
}

/** Incremental writes to the client. [write] writes and flushes; [close] ends the stream. */
public interface ModeStreamSink {
    public suspend fun write(bytes: ByteArray)

    public suspend fun flush()

    public suspend fun close()
}

/** Suspends until the client disconnects from a streamed response. */
public fun interface ModeDisconnect {
    public suspend fun await()
}
