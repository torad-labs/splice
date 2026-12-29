package splice.codemode.nativehost.grpc

import com.google.protobuf.DynamicMessage
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.put
import splice.codemode.nativehost.NativeOperation
import splice.codemode.nativehost.grpc.command.NativeGrpcCommandRunner
import splice.core.util.JsonScalars
import splice.upstream.failure.CODE_MODE_SESSION_CLOSED_ERROR
import java.io.IOException

/** Translates the existing internal envelopes into the current host's independent RPCs. */
internal class NativeGrpcOperationsBridge(
    private val channel: NativeGrpcChannel,
    private val scope: CoroutineScope,
    private val sessions: NativeGrpcSessions,
    private val controls: NativeGrpcControls,
    private val delegates: NativeGrpcDelegates,
    private val sink: NativeGrpcRunSink,
) {
    private val commands = NativeGrpcCommandRunner(scope, sink)
    private val answers = NativeGrpcCellAnswers(sink)

    fun send(frame: JsonObject, operation: NativeOperation?): Job? {
        when (val type = JsonScalars.str(frame, "type")) {
            "operation/request" -> operation(frame, operation)
            "delegate/response" -> return delegates.answer(frame)
            "operation/observe", "operation/cancel", "operation/yield", "operation/abandon" -> {
                val id = requireNotNull(JsonScalars.long(frame, "id"))
                return scope.launch { controls.control(type, id) }
            }
            else -> throw IOException("Unknown internal CodeMode frame")
        }
        return null
    }

    private fun operation(frame: JsonObject, operation: NativeOperation?) {
        val id = requireNotNull(JsonScalars.long(frame, "id"))
        val request = frame.getValue("request").jsonObject
        val alias = requireNotNull(JsonScalars.str(request, "sessionId"))
        if (JsonScalars.str(request, "method") == "session/open") {
            val message = NativeGrpcRequests.open(request)
            operation?.markDispatched()
            commands.launch(id, null, "session opening", owner = operation) {
                sessions.open(alias, message)
                buildJsonObject { put("type", "session/ready"); put("sessionId", alias) }
            }
            return
        }
        val session = sessions.get(alias)
        if (session == null) {
            if (JsonScalars.str(request, "method") == "session/shutdown") {
                sink.emit(NativeGrpcFrames.response(id, closed(alias)))
            } else {
                sink.emit(NativeGrpcFrames.failed(id, CODE_MODE_SESSION_CLOSED_ERROR))
            }
            return
        }
        dispatch(id, operation, session, request)
    }

    private fun dispatch(id: Long, owner: NativeOperation?, session: NativeGrpcSession, request: JsonObject) {
        when (JsonScalars.str(request, "method")) {
            "session/execute" -> controls.execute(owner, id, session, request.getValue("request").jsonObject)
            "session/wait" -> controls.wait(owner, id, session, request.getValue("request").jsonObject)
            "session/terminate" -> {
                val cell = requireNotNull(JsonScalars.str(request, "cellId"))
                val message = NativeGrpcWire.message(
                    "TerminateRequest",
                    mapOf("session_id" to session.id, "cell_id" to cell),
                )
                owner?.markDispatched()
                commands.launch(id, session, "termination", owner = owner) { terminate(session, cell, message) }
            }
            "session/shutdown" -> {
                owner?.markDispatched()
                commands.launch(id, session, "session shutdown") {
                    try {
                        sessions.close(session.localId)
                    } finally {
                        sink.closed(session)
                    }
                    closed(session.localId)
                }
            }
            else -> throw IOException("Unknown CodeMode operation")
        }
    }

    private suspend fun terminate(session: NativeGrpcSession, cell: String, message: DynamicMessage): JsonObject {
        val response = NativeGrpcDeadlines.startup("termination") {
            channel.unary(NativeGrpcRequest("Terminate", message, session.route, timeoutMillis = null))
        }
        return answers.settled(session, cell, response).value
    }

    private fun closed(alias: String): JsonObject = buildJsonObject {
        put("type", "session/closed")
        put("sessionId", alias)
    }
}
