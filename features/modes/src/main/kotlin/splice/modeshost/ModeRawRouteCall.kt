// NEW: a mode's raw or streamed management route served on the control port (modes/README.md, "The contract"):
// exact bounded request bytes, path parameters, headers and a host service in; JSON, bytes or an incrementally
// flushed stream with client-disconnect detection out.
package splice.modeshost

import io.ktor.http.ContentType
import io.ktor.http.HttpStatusCode
import io.ktor.http.content.OutgoingContent
import io.ktor.server.application.ApplicationCall
import io.ktor.server.netty.NettyApplicationCall
import io.ktor.server.request.httpMethod
import io.ktor.server.request.path
import io.ktor.server.request.receiveChannel
import io.ktor.server.response.header
import io.ktor.server.response.respond
import io.ktor.server.response.respondBytes
import io.ktor.server.response.respondText
import io.ktor.server.routing.RoutingCall
import io.ktor.utils.io.ByteWriteChannel
import io.ktor.utils.io.readAvailable
import io.ktor.utils.io.writeFully
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.launch
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import splice.core.util.Cancellables
import splice.core.util.DaemonLog
import splice.core.util.HandledFailures
import splice.core.util.LogSink
import splice.core.wire.HttpStatus
import splice.http.ClientConnectionClose
import splice.http.JsonReply
import splice.modes.api.ModeDisconnect
import splice.modes.api.ModeHost
import splice.modes.api.ModeRawContext
import splice.modes.api.ModeRawRequest
import splice.modes.api.ModeRawResponse
import splice.modes.api.ModeRawRoute
import splice.modes.api.ModeStore
import splice.modes.api.ModeStreamSink
import java.io.ByteArrayOutputStream
import java.io.IOException

public class ModeRawRouteCall(
    private val mode: String,
    private val route: ModeRawRoute,
    private val store: ModeStore,
    private val host: ModeHost,
    private val log: LogSink = LogSink(DaemonLog::write),
) {
    private val paths = ModeRoutePaths()

    public suspend fun answer(call: RoutingCall) {
        val request = when (val read = read(call)) {
            is RawBody.TooLarge -> {
                reply(call, HttpStatusCode.PayloadTooLarge, "request body too large")
                return
            }
            is RawBody.Read -> read.request
        }
        val built = ModeRawRequest(
            method = call.request.httpMethod.value,
            path = call.request.path(),
            params = request.params,
            query = query(call),
            headers = headers(call),
            body = request.body,
            context = ModeRawContext(store, host),
        )
        val response = when (val run = ModeFailure.suspend(mode) { route.handler.handle(built) }) {
            is ModeRun.Done -> run.value
            is ModeRun.Threw -> ModeRawResponse.Json(
                HttpStatus.INTERNAL_SERVER_ERROR,
                buildJsonObject { put("error", run.said) },
            )
        }
        answer(call, response)
    }

    private suspend fun read(call: ApplicationCall): RawBody {
        val params = paths.params(route.path, call.request.path())
            ?: return RawBody.Read(ReadRequest(emptyMap(), null))
        val channel = call.request.receiveChannel()
        val out = ByteArrayOutputStream()
        val buffer = ByteArray(RAW_ROUTE_READ_BUFFER_BYTES)
        val limit = route.maxRequestBytes.coerceAtLeast(0)
        var reading = true
        while (reading) {
            val count = channel.readAvailable(buffer, 0, buffer.size)
            when {
                count < 0 -> reading = false
                count == 0 -> if (!channel.awaitContent(1)) reading = false
                else -> {
                    if (out.size() + count > limit) {
                        // Drain nothing more: the address is refused 413 and the connection closed by Ktor.
                        return RawBody.TooLarge
                    }
                    out.write(buffer, 0, count)
                }
            }
        }
        val bytes = out.toByteArray()
        return RawBody.Read(ReadRequest(params, bytes.takeIf { it.isNotEmpty() }))
    }

    private fun query(call: ApplicationCall): Map<String, String> =
        call.request.queryParameters.entries().associate { (key, values) -> key to values.first() }

    private fun headers(call: ApplicationCall): Map<String, List<String>> {
        val out = LinkedHashMap<String, List<String>>()
        call.request.headers.entries().forEach { (name, values) ->
            if (name.lowercase() !in credentialHeaders) out[name] = values
        }
        return out
    }

    private suspend fun answer(call: RoutingCall, response: ModeRawResponse) {
        val headers = when (response) {
            is ModeRawResponse.Json -> response.headers
            is ModeRawResponse.Bytes -> response.headers
            is ModeRawResponse.Stream -> response.headers
        }
        headers.forEach { (name, value) -> call.response.header(name, value) }
        when (response) {
            is ModeRawResponse.Json -> JsonReply(
                HttpStatusCode.fromValue(response.status),
                response.body.toString(),
            ).send(call)
            is ModeRawResponse.Bytes -> call.respondBytes(
                response.bytes,
                ContentType.parse(response.contentType),
                HttpStatusCode.fromValue(response.status),
            )
            is ModeRawResponse.Stream -> stream(call, response)
        }
    }

    private suspend fun stream(call: RoutingCall, response: ModeRawResponse.Stream) {
        call.response.status(HttpStatusCode.fromValue(response.status))
        call.respond(StreamContent(call, response, log))
    }

    private suspend fun reply(call: RoutingCall, status: HttpStatusCode, message: String) {
        val body = buildJsonObject { put("error", message) }.toString()
        call.respondText(body, ContentType.Application.Json, status)
    }

    private sealed class RawBody {
        data class Read(val request: ReadRequest) : RawBody()
        data object TooLarge : RawBody()
    }

    private data class ReadRequest(val params: Map<String, String>, val body: ByteArray?)

    private class StreamContent(
        private val call: RoutingCall,
        private val response: ModeRawResponse.Stream,
        private val log: LogSink,
    ) : OutgoingContent.WriteChannelContent() {
        override val contentType: ContentType = try {
            ContentType.parse(response.contentType)
        } catch (failure: IllegalArgumentException) {
            HandledFailures.record("modes.route.content_type", failure)
            ContentType.Application.OctetStream
        }

        override suspend fun writeTo(channel: ByteWriteChannel) {
            val attempt = Cancellables.runCatchingBestEffort {
                // Flush committed headers before the first record, as Ktor otherwise buffers a fully read body.
                (call.pipelineCall.engineCall as? NettyApplicationCall)?.context?.flush()
                val closed = CompletableDeferred<Unit>()
                coroutineScope {
                    val watcher = launch {
                        ClientConnectionClose.await(call)
                        closed.complete(Unit)
                    }
                    val sink = ChannelSink(channel)
                    try {
                        response.stream.pump(sink, ModeDisconnect { closed.await() })
                    } finally {
                        watcher.cancel()
                    }
                }
            }
            attempt.exceptionOrNull()?.let { failure ->
                val operation = if (failure is IOException) "modes.route.stream_closed" else "modes.route.stream_failed"
                HandledFailures.recordTypeOnly(operation, failure, log)
            }
        }
    }

    private class ChannelSink(private val channel: ByteWriteChannel) : ModeStreamSink {
        override suspend fun write(bytes: ByteArray) {
            channel.writeFully(bytes)
            channel.flush()
        }

        override suspend fun flush() {
            channel.flush()
        }

        override suspend fun close() {
            channel.flushAndClose()
        }
    }

    private val credentialHeaders = setOf("authorization", "proxy-authorization", "cookie", "set-cookie", "x-api-key")
}

// why: reads raw bodies in 8 KiB chunks so an upload past the route limit is cut off without holding it.
private const val RAW_ROUTE_READ_BUFFER_BYTES = 8192
