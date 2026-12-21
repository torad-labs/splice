package splice.observability.export

import io.opentelemetry.api.common.Attributes
import io.opentelemetry.api.common.Value
import io.opentelemetry.api.logs.Severity
import io.opentelemetry.api.trace.SpanContext
import io.opentelemetry.api.trace.SpanKind
import io.opentelemetry.sdk.common.InstrumentationScopeInfo
import io.opentelemetry.sdk.resources.Resource
import io.opentelemetry.sdk.trace.data.EventData
import io.opentelemetry.sdk.trace.data.LinkData
import io.opentelemetry.sdk.trace.data.StatusData

/** Exact existing trace/span identity, with no payload-bearing SDK attributes, event names or status descriptions. */
internal class ExportSpan(
    private val name: String,
    private val context: SpanContext,
    private val parent: SpanContext,
    private val start: Long,
    private val end: Long,
    private val attributes: Attributes,
    private val status: StatusData,
) : ExportSpanDefaults() {
    override fun getName(): String = name
    override fun getKind(): SpanKind = SpanKind.INTERNAL
    override fun getSpanContext(): SpanContext = context
    override fun getParentSpanContext(): SpanContext = parent
    override fun getStartEpochNanos(): Long = start
    override fun getEndEpochNanos(): Long = end
    override fun getAttributes(): Attributes = attributes
    override fun getStatus(): StatusData = status
    override fun getTotalAttributeCount(): Int = attributes.size()
}

internal abstract class ExportSpanDefaults : ExportSpanScope {
    override fun getEvents(): List<EventData> = emptyList()
    override fun getLinks(): List<LinkData> = emptyList()
    override fun hasEnded(): Boolean = true
    override fun getTotalRecordedEvents(): Int = 0
    override fun getTotalRecordedLinks(): Int = 0

    override fun getInstrumentationScopeInfo(): InstrumentationScopeInfo = ExportResource.scope
    override fun getResource(): Resource = ExportResource.resource
}

internal class ExportLog(private val event: ExportEvent) : ExportLogBody {
    override fun getResource(): Resource = ExportResource.resource
    override fun getInstrumentationScopeInfo(): InstrumentationScopeInfo = ExportResource.scope
    override fun getTimestampEpochNanos(): Long = event.atNanos
    override fun getObservedTimestampEpochNanos(): Long = event.atNanos
    override fun getSpanContext(): SpanContext = event.context
    override fun getSeverity(): Severity = Severity.INFO
    override fun getSeverityText(): String = "INFO"
    override fun getBodyValue(): Value<String> = Value.of(event.kind.name)
    override fun getEventName(): String = "splice." + event.kind.name.lowercase()
    override fun getAttributes(): Attributes = event.attributes
    override fun getTotalAttributeCount(): Int = event.attributes.size()
}

internal object ExportResource {
    val resource: Resource = Resource.create(
        Attributes.of(io.opentelemetry.api.common.AttributeKey.stringKey("service.name"), "splice"),
    )
    val scope: InstrumentationScopeInfo = InstrumentationScopeInfo.builder("splice.operator").setVersion("1").build()
}
