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
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.JsonObject
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import splice.codemode.nativeProcessTest
import splice.codemode.nativehost.grpc.NativeGrpcFields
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
import java.util.concurrent.atomic.AtomicInteger

private const val SESSION: String = "session"
private const val YIELDING: String = "yield_control()"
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

    // A cell that a caller drops as it hears its session is gone went with the session. Codex sends nothing for it.
    @Test
    fun `a script dropped as its session is reported lost sends the host nothing`() =
        connected { forgetful, host ->
            val script = host.operation(
                NativeRequests.execute(SESSION, YIELDING, emptyList(), NativeCodeModeOptions()),
                execute = true,
            )
            NativeFrames.value(script.response.await())
            NativeFrames.value(checkNotNull(script.initial).await())
            val wait = host.prepare()
            // Runs while the wait's failure is being reported, so the drop comes before anything else.
            wait.response.invokeOnCompletion {
                runBlocking { host.send(NativeRequests.control("operation/abandon", script.id))?.join() }
            }

            host.dispatch(wait, NativeRequests.wait(SESSION, "cell", yieldTimeMs = 1))
            wait.response.await()

            assertEquals(0, forgetful.terminated.get(), "a Terminate went to the lost session")
        }

    private fun lostWith(request: JsonObject): Unit = connected { _, host ->
        assertTrue(host.hasSession(SESSION))
        val operation = host.prepare(JsonScalars.str(request, "method") == "session/execute")
        // Read on the thread that reports the failure, before that thread does anything else.
        val usableWhenTold = CompletableDeferred<Boolean>()
        operation.response.invokeOnCompletion { usableWhenTold.complete(host.hasSession(SESSION)) }

        host.dispatch(operation, request)

        assertFalse(usableWhenTold.await(), "the caller was told of a lost session that still took requests")
        val result = operation.response.await().getValue("result") as JsonObject
        assertEquals("error", JsonScalars.str(result, "status"))
        assertTrue("no such session" in JsonScalars.str(result, "message").orEmpty(), "$result")
    }

    private fun connected(test: suspend (ForgetfulHost, NativeConnection) -> Unit): Unit = nativeProcessTest {
        ForgetfulHost().use { forgetful ->
            val scope = LifecycleScope(Dispatchers.IO)
            val host = NativeConnection(forgetful.process, scope, Dispatchers.IO, NativeConnectionClosed {})
            try {
                host.handshake()
                NativeFrames.value(host.operation(NativeRequests.open(SESSION, HEAP_BYTES)).response.await())
                test(forgetful, host)
            } finally {
                host.close()
                scope.cancel()
            }
        }
    }
}

/** Opens a session, then answers what is asked of it with NOT_FOUND, as a host that dropped it does. */
private class ForgetfulHost : AutoCloseable {
    /** How many Terminate requests came. */
    val terminated = AtomicInteger()

    private val server = NettyServerBuilder.forAddress(InetSocketAddress(InetAddress.getLoopbackAddress(), 0))
        .addService(
            ServerServiceDefinition.builder("codex.code_mode.v1.CodeModeHost")
                .addMethod(
                    NativeGrpcWire.method("OpenSession"),
                    answering { call, _ ->
                        val opened = NativeGrpcWire.message("SessionOpened", mapOf("session_id" to "host-session"))
                        call.sendHeaders(Metadata())
                        call.sendMessage(NativeGrpcWire.message("SessionEvent", mapOf("opened" to opened)))
                    },
                )
                .addMethod(
                    NativeGrpcWire.method("SubscribeToToolCalls"),
                    answering { call, _ -> call.sendHeaders(Metadata()) },
                )
                .addMethod(NativeGrpcWire.method("Execute"), answering(::execute))
                .addMethod(NativeGrpcWire.method("Wait"), answering { call, _ -> forgot(call) })
                .addMethod(
                    NativeGrpcWire.method("Terminate"),
                    answering { call, _ ->
                        terminated.incrementAndGet()
                        forgot(call)
                    },
                )
                .build(),
        )
        .build()
        .start()

    val process: Process = SocketProcess(Socket(InetAddress.getLoopbackAddress(), server.port))

    /** Runs [YIELDING] as far as its first yield. */
    private fun execute(call: ServerCall<DynamicMessage, DynamicMessage>, request: DynamicMessage) {
        if (NativeGrpcFields.text(request, "source") != YIELDING) return forgot(call)
        val execution = NativeGrpcFields.text(request, "execution_id")
        val admitted = mapOf("execution_id" to execution, "cell_id" to "cell")
        val started = NativeGrpcWire.message("ExecutionStarted", admitted)
        val yielded = NativeGrpcWire.message("ExecutionYielded")
        val outcome = NativeGrpcWire.message("ExecutionOutcome", mapOf("cell_id" to "cell", "yielded" to yielded))
        call.sendHeaders(Metadata())
        call.sendMessage(NativeGrpcWire.message("ExecuteEvent", mapOf("started" to started)))
        call.sendMessage(NativeGrpcWire.message("ExecuteEvent", mapOf("outcome" to outcome)))
        call.close(Status.OK, Metadata())
    }

    private fun forgot(call: ServerCall<DynamicMessage, DynamicMessage>) =
        call.close(Status.NOT_FOUND.withDescription("no such session"), Metadata())

    private fun answering(answer: ForgetfulAnswer) =
        ServerCallHandler<DynamicMessage, DynamicMessage> { call, _ ->
            call.request(1)
            object : ServerCall.Listener<DynamicMessage>() {
                override fun onMessage(message: DynamicMessage) = answer.to(call, message)
            }
        }

    override fun close() {
        process.destroyForcibly()
        server.shutdownNow().awaitTermination()
    }
}

private fun interface ForgetfulAnswer {
    fun to(call: ServerCall<DynamicMessage, DynamicMessage>, request: DynamicMessage)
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
