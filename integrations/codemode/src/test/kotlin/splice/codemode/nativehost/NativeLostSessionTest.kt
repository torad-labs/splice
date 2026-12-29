// A host that has given a session up, over real gRPC: whoever is told so may ask again at once, and must not be handed
// the session that was just lost. Codex's own client opens another one.
package splice.codemode.nativehost

import com.google.protobuf.DynamicMessage
import io.grpc.Metadata
import io.grpc.ServerCall
import io.grpc.ServerCallHandler
import io.grpc.ServerServiceDefinition
import io.grpc.Status
import io.grpc.netty.shaded.io.grpc.netty.NettyServerBuilder
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.cancel
import kotlinx.serialization.json.JsonObject
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import splice.codemode.nativeProcessTest
import splice.codemode.nativehost.grpc.NativeGrpcWire
import splice.core.util.JsonScalars
import splice.upstream.LifecycleScope
import splice.upstream.codemode.NativeCodeModeOptions
import java.io.InputStream
import java.io.OutputStream
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.Socket
import java.util.concurrent.CompletableFuture

private const val SESSION: String = "session"
private const val HEAP_BYTES: Long = 16L * 1_024 * 1_024

class NativeLostSessionTest {
    @Test
    fun `a wait that finds its session gone is told so once the session is out of use`() =
        lostWith(NativeRequests.wait(SESSION, "cell", yieldTimeMs = 1))

    @Test
    fun `a termination that finds its session gone is told so once the session is out of use`() =
        lostWith(NativeRequests.terminate(SESSION, "cell"))

    @Test
    fun `an execution that finds its session gone is told so once the session is out of use`() =
        lostWith(NativeRequests.execute(SESSION, "text('x')", emptyList(), NativeCodeModeOptions()))

    private fun lostWith(request: JsonObject): Unit = nativeProcessTest {
        ForgetfulHost().use { forgetful ->
            val scope = LifecycleScope(Dispatchers.IO)
            val host = NativeConnection(forgetful.process, scope, Dispatchers.IO, NativeConnectionClosed {})
            try {
                host.handshake()
                NativeFrames.value(host.operation(NativeRequests.open(SESSION, HEAP_BYTES)).response.await())
                assertTrue(host.hasSession(SESSION))
                val execute = JsonScalars.str(request, "method") == "session/execute"
                val operation = host.prepare(execute)
                // Read on the thread that reports the failure, before that thread does anything else.
                val usableWhenTold = CompletableDeferred<Boolean>()
                operation.response.invokeOnCompletion { usableWhenTold.complete(host.hasSession(SESSION)) }

                host.dispatch(operation, request)

                assertFalse(usableWhenTold.await(), "the caller was told of a lost session that still took requests")
                val result = operation.response.await().getValue("result") as JsonObject
                assertEquals("error", JsonScalars.str(result, "status"))
                assertTrue("no such session" in JsonScalars.str(result, "message").orEmpty(), "$result")
            } finally {
                host.close()
                scope.cancel()
            }
        }
    }
}

/** Opens a session, then answers everything asked of it with NOT_FOUND, as a host that dropped it does. */
private class ForgetfulHost : AutoCloseable {
    private val server = NettyServerBuilder.forAddress(InetSocketAddress(InetAddress.getLoopbackAddress(), 0))
        .addService(
            ServerServiceDefinition.builder("codex.code_mode.v1.CodeModeHost")
                .addMethod(
                    NativeGrpcWire.method("OpenSession"),
                    answering { call ->
                        val opened = NativeGrpcWire.message("SessionOpened", mapOf("session_id" to "host-session"))
                        call.sendHeaders(Metadata())
                        call.sendMessage(NativeGrpcWire.message("SessionEvent", mapOf("opened" to opened)))
                    },
                )
                .addMethod(NativeGrpcWire.method("SubscribeToToolCalls"), answering { it.sendHeaders(Metadata()) })
                .addMethod(NativeGrpcWire.method("Execute"), answering(::forgot))
                .addMethod(NativeGrpcWire.method("Wait"), answering(::forgot))
                .addMethod(NativeGrpcWire.method("Terminate"), answering(::forgot))
                .build(),
        )
        .build()
        .start()

    val process: Process = SocketProcess(Socket(InetAddress.getLoopbackAddress(), server.port))

    private fun forgot(call: ServerCall<DynamicMessage, DynamicMessage>) =
        call.close(Status.NOT_FOUND.withDescription("no such session"), Metadata())

    private fun answering(answer: ForgetfulAnswer) =
        ServerCallHandler<DynamicMessage, DynamicMessage> { call, _ ->
            call.request(1)
            object : ServerCall.Listener<DynamicMessage>() {
                override fun onHalfClose() = answer.to(call)
            }
        }

    override fun close() {
        process.destroyForcibly()
        server.shutdownNow().awaitTermination()
    }
}

private fun interface ForgetfulAnswer {
    fun to(call: ServerCall<DynamicMessage, DynamicMessage>)
}

/** A host process as Splice sees one, whose stdin and stdout are a connection to the test's own gRPC server. */
private class SocketProcess(private val socket: Socket) : Process() {
    private val exited = CompletableFuture<Process>()

    override fun getOutputStream(): OutputStream = socket.getOutputStream()

    override fun getInputStream(): InputStream = socket.getInputStream()

    override fun getErrorStream(): InputStream = InputStream.nullInputStream()

    override fun waitFor(): Int = exited.thenApply { 0 }.get()

    override fun exitValue(): Int = if (exited.isDone) 0 else throw IllegalThreadStateException("still running")

    override fun isAlive(): Boolean = !exited.isDone

    override fun onExit(): CompletableFuture<Process> = exited

    override fun destroy() {
        socket.close()
        exited.complete(this)
    }

    override fun destroyForcibly(): Process = apply { destroy() }
}
