package splice.codemode

import io.opentelemetry.sdk.common.CompletableResultCode
import io.opentelemetry.sdk.trace.data.SpanData
import io.opentelemetry.sdk.trace.export.SpanExporter
import kotlinx.coroutines.CompletableDeferred
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import splice.codemode.nativehost.grpc.NativeGrpcFrames
import splice.core.util.Cancellables
import splice.upstream.codemode.CodeModeResult
import splice.upstream.codemode.CodeModeStep
import splice.upstream.codemode.NativeCodeModeOptions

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
