package splice.codemode

import io.opentelemetry.sdk.common.CompletableResultCode
import io.opentelemetry.sdk.trace.data.SpanData
import io.opentelemetry.sdk.trace.export.SpanExporter
import kotlinx.coroutines.CompletableDeferred

/** Reports when the native host has answered a script's execute request. */
internal class ExecutionFinished : SpanExporter {
    val ready = CompletableDeferred<Unit>()

    override fun export(spans: Collection<SpanData>): CompletableResultCode {
        if (spans.any { it.name == "code_mode.grpc.execute" }) ready.complete(Unit)
        return CompletableResultCode.ofSuccess()
    }

    override fun flush(): CompletableResultCode = CompletableResultCode.ofSuccess()
    override fun shutdown(): CompletableResultCode = CompletableResultCode.ofSuccess()
}
