package splice.codemode

import io.opentelemetry.sdk.common.CompletableResultCode
import io.opentelemetry.sdk.trace.data.SpanData
import io.opentelemetry.sdk.trace.export.SpanExporter
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineName
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNotNull
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import splice.codemode.nativehost.grpc.NativeGrpcFrames
import splice.core.util.Cancellables
import splice.upstream.codemode.CodeModeResult
import splice.upstream.codemode.CodeModeStep
import splice.upstream.codemode.NativeCodeModeOptions
import java.util.concurrent.atomic.AtomicReference
import kotlin.coroutines.CoroutineContext

// why: a failed release never ends the wait; the host answers an abandoned script within milliseconds.
private const val RELEASE_MS: Long = 10_000

class NativeCallbackCancellationTest {
    @Test
    fun `a failed script withdraws both canceled calls before a delayed client can execute them`() = nativeProcessTest {
        val finished = ExecutionFinished()
        NativeCodeModeRuntime(traceExporter = finished).use { runtime ->
            val cell = runtime.startSession(
                "aborted",
                """
                    const pending = [tools.Left({}), tools.Right({})];
                    await new Promise(resolve => setTimeout(resolve, 80));
                    throw new Error("synthetic stop");
                """.trimIndent(),
                setOf("Left", "Right"),
            )
            // Observe only after the native host has finished the script, not when its first request arrives.
            finished.ready.await()
            val first = cell.advance()
            if (first is CodeModeStep.Calls) {
                cell.advance(first.calls.map { CodeModeResult(it.id, "synthetic") })
                error("A finished script exposed canceled tools: ${first.calls.map { it.name }}")
            }
            assertTrue(first is CodeModeStep.Completed && first.error?.contains("synthetic stop") == true, "$first")
        }
    }

    @Test
    fun `withdrawn siblings do not break the live call or weaken result validation`() = nativeProcessTest {
        NativeCodeModeRuntime().use { runtime ->
            val cell = runtime.startNativeSession(
                "mixed",
                "text(await tools.Keep({}));",
                setOf("Keep", "Withdraw"),
                emptyMap(),
                NativeCodeModeOptions(),
            )
            // Drive the two host streams in order: invoke, invoke, cancel, cancel. Keep is a real promise.
            val binding = runtime.logicalSession("mixed").current()
            val request = buildJsonObject {
                put("type", "tool/invoke")
                put(
                    "invocation",
                    buildJsonObject {
                        put("cell_id", binding.remoteCellId(cell.cellId))
                        put("tool_name", buildJsonObject { put("name", "Withdraw") })
                        put("tool_kind", "function")
                    },
                )
            }
            val ids = listOf("a", "b")
            ids.forEach { binding.host.receive(NativeGrpcFrames.delegate(it, binding.id, request)) }
            ids.forEach { binding.host.receive(NativeGrpcFrames.cancelled(JsonPrimitive(it))) }

            val issued = (cell.advance() as CodeModeStep.Calls).calls
            assertEquals(listOf("Keep"), issued.map { it.name })
            val answer = CodeModeResult(issued.single().id, "good")
            val duplicate = Cancellables.runCatchingBestEffort { cell.submitResults(listOf(answer, answer)) }
            assertTrue(duplicate.exceptionOrNull() is IllegalArgumentException)
            val foreign = Cancellables.runCatchingBestEffort {
                cell.submitResults(listOf(answer, answer.copy(id = "x")))
            }
            assertTrue(foreign.exceptionOrNull() is IllegalArgumentException)
            val done = cell.advance(listOf(answer)) as CodeModeStep.Completed
            assertEquals("good", done.output)
        }
    }

    @Test
    fun `a script closed while its answers are sent withdraws the rest`() = nativeProcessTest {
        val dispatcher = InterruptedDispatcher(CoroutineName("answers"))
        NativeCodeModeRuntime(ioDispatcher = dispatcher).use { runtime ->
            val cell = runtime.startNativeSession(
                "closing",
                "await Promise.all([tools.Left({}), tools.Right({})]);",
                setOf("Left", "Right"),
                emptyMap(),
                NativeCodeModeOptions(),
            )
            val calls = (cell.advance() as CodeModeStep.Calls).calls
            assertEquals(2, calls.size)
            // Both answers are accepted, then the script closes as the first one leaves.
            dispatcher.before.set(Runnable(cell::close))

            withContext(dispatcher.interrupted) { cell.submitResults(calls.map { CodeModeResult(it.id, "late") }) }

            assertNull(dispatcher.before.get(), "the script was not closed while its answers were sent")
        }
    }

    @Test
    fun `a start canceled after its script was sent leaves none of the script's calls behind`() = nativeProcessTest {
        val dispatcher = InterruptedDispatcher(CoroutineName("start"))
        NativeCodeModeRuntime(ioDispatcher = dispatcher).use { runtime ->
            runtime.openNativeSession("canceled")
            val binding = runtime.logicalSession("canceled").current()
            val calls = binding.host.events.cell(binding.id, "1")
            val starting = launch(dispatcher.interrupted, start = CoroutineStart.LAZY) {
                runtime.startSession("canceled", "await tools.Left({});", setOf("Left"))
            }
            dispatcher.after.set(Runnable(starting::cancel))

            starting.join()

            assertTrue(starting.isCancelled, "the start finished before it was canceled")
            val released = withTimeoutOrNull(RELEASE_MS) { for (call in calls) assertTrue(call.isNotEmpty()) }
            assertNotNull(released, "the canceled script's calls were still held")
        }
    }

    /** Runs one action around the first piece of host work that a coroutine named [interrupted] sends. */
    private class InterruptedDispatcher(val interrupted: CoroutineName) : CoroutineDispatcher() {
        val before = AtomicReference<Runnable?>()
        val after = AtomicReference<Runnable?>()

        override fun dispatch(context: CoroutineContext, block: Runnable) {
            if (context[CoroutineName] != interrupted) return Dispatchers.IO.dispatch(context, block)
            before.getAndSet(null)?.run()
            val then = after.getAndSet(null)
            Dispatchers.IO.dispatch(context) {
                block.run()
                then?.run()
            }
        }
    }

    private class ExecutionFinished : SpanExporter {
        val ready = CompletableDeferred<Unit>()

        override fun export(spans: Collection<SpanData>): CompletableResultCode {
            if (spans.any { it.name == "code_mode.grpc.execute" }) ready.complete(Unit)
            return CompletableResultCode.ofSuccess()
        }

        override fun flush(): CompletableResultCode = CompletableResultCode.ofSuccess()
        override fun shutdown(): CompletableResultCode = CompletableResultCode.ofSuccess()
    }
}
