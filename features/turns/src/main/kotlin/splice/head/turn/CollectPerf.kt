// NEW: collect-only downstream delivery owns the final perf publication and first successful client flush.
package splice.head.turn

import io.ktor.http.ContentType
import io.ktor.http.HttpStatusCode
import io.ktor.http.content.OutgoingContent
import io.ktor.http.withCharset
import io.ktor.utils.io.ByteWriteChannel
import io.ktor.utils.io.writeStringUtf8
import splice.core.failure.FailureCause
import splice.core.perf.OutcomeTag
import splice.core.perf.TurnPerf
import splice.core.perf.observation.PerfRequestRecorder
import splice.core.util.JsonWire
import splice.head.perf.PerfFailure
import splice.head.wire.observation.DeliveredBody
import splice.head.wire.observation.DeliveryObservation

/** A collect turn holds its ending, not its snapshot, until downstream delivery has settled. A turn whose client left
 *  runs on past its call, so its ending is held until its own drive ends. */
internal class CollectPerf {
    private class Publication(
        private val telemetry: TurnTelemetry,
        private val outcome: String,
        private val rateLimited: Boolean,
        private val failure: PerfFailure,
        private val cause: FailureCause?,
    ) {
        fun publish(drive: TurnDrive) = telemetry.recordSnapshot(drive, outcome, rateLimited, failure, cause)
    }

    private val lock = Any()
    private var deferred = false
    private var published = false
    private var pending: Publication? = null

    fun defer() {
        synchronized(lock) { deferred = true }
    }

    /** Streaming remains immediate. A deferred ending is claimed once, including cancellation cleanup. [cause] is
     *  the cause a row written ahead of its error ends on (TurnTelemetry.recordPerf). */
    fun hold(
        telemetry: TurnTelemetry,
        outcome: String,
        rateLimited: Boolean,
        failure: PerfFailure,
        cause: FailureCause?,
    ): Boolean = synchronized(lock) {
        if (!deferred) {
            false
        } else {
            if (!published && pending == null) pending = Publication(telemetry, outcome, rateLimited, failure, cause)
            true
        }
    }

    /** Writes the held ending, once. Called in collect's finally after the engine's suspending write returns or fails,
     *  and where a detached drive ends: a call whose client left has no ending to write yet. */
    fun publish(drive: TurnDrive) {
        val publication = synchronized(lock) {
            pending?.also {
                pending = null
                published = true
            }
        }
        publication?.publish(drive)
    }
}

/** Ktor awaits WriteChannelContent.writeTo; there is no detached writer racing perf publication. */
internal class CollectedReply(
    private val body: String,
    override val status: HttpStatusCode,
    private val perf: TurnPerf? = null,
    private val observations: PerfRequestRecorder? = perf?.observations,
    private val outcome: String? = null,
) : OutgoingContent.WriteChannelContent() {
    override val contentType: ContentType = ContentType.Application.Json.withCharset(Charsets.UTF_8)
    override val contentLength: Long = JsonWire.byteSize(body)

    override suspend fun writeTo(channel: ByteWriteChannel) {
        val started = observations?.elapsedMs()
        val output = if (body.isNotEmpty()) FirstByteChannel(channel, perf, observations) else channel
        var delivered = false
        try {
            output.writeStringUtf8(body)
            output.flush()
            delivered = true
        } finally {
            if (!delivered) observations?.finish(OutcomeTag.CLIENT_ABORT.wire)
        }
        val elapsed = started?.let { observations.elapsedMs() - it } ?: 0L
        DeliveryObservation.body(observations, DeliveredBody(body, contentLength, elapsed, status.value, outcome))
    }

    /** Encoding can flush before writeStringUtf8 returns; a later failure cannot erase delivered bytes. */
    private class FirstByteChannel(
        private val output: ByteWriteChannel,
        private val perf: TurnPerf?,
        private val observations: PerfRequestRecorder?,
    ) : ByteWriteChannel by output {
        override suspend fun flush() {
            output.flush()
            perf?.firstClientByte()
            DeliveryObservation.firstByte(observations)
        }
    }
}
