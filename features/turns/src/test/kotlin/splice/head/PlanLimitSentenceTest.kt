// NEW: the line a plan-limit ending speaks: the reset the provider named, in the zone its head speaks in. It is the
// same line for the client and the trace, so the two cannot name different instants or name one differently.
// Rewritten by failure-handling slice 2 (2026-10-26): the line is the turn voice's, and the trace keeps its sentence
// (final-design.md section 10, "trace equals client"). The ending runs through TurnKnownEnd and the real emitter.
package splice.head

import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import splice.core.failure.FailureCause
import splice.core.failure.FailureEvidence
import splice.core.failure.HeadVoice
import splice.core.failure.Lift
import splice.core.failure.LiftSource
import splice.core.failure.LimitWindow
import splice.core.failure.RequestFacts
import splice.core.failure.TurnVoice
import splice.core.failure.VoiceFacts
import splice.core.usage.PlanLimit
import splice.core.util.ElapsedClock
import splice.core.util.LocalTimeText
import splice.core.util.LogSink
import splice.head.perf.PerfStats
import splice.head.turn.TurnDrive
import splice.head.turn.TurnKnownEnd
import splice.head.turn.TurnTelemetry
import splice.head.wire.SseEmitterFactory
import splice.head.wire.StreamWiring
import splice.head.wire.TurnTrace
import splice.storage.io.AsyncFileIo
import splice.upstream.transport.UpstreamFailed
import java.nio.file.Files
import java.nio.file.Path
import java.time.Instant
import java.time.ZoneId
import java.util.concurrent.CopyOnWriteArrayList

private val RESET = Instant.parse("2026-10-05T00:00:00Z")
private const val TOKYO = "Asia/Tokyo"
private const val TOO_MANY_REQUESTS = 429

class PlanLimitSentenceTest {

    private val meta = solMeta()

    private val provider = claudexProvider()

    @Test
    fun `a plan-limit ending's trace says the line its client read, the reset as the head's zone reads it`(
        @TempDir tmp: Path,
    ) = runBlocking {
        val voice = HeadVoice("claudex", "claudex login", VoiceFacts(zone = ZoneId.of(TOKYO)))
            .turn(RequestFacts(compaction = false, firstExchange = false))
        val log = LogSink { }
        val telemetry = TurnTelemetry("codex", PerfStats(tmp.resolve("perf.jsonl")), log, ElapsedClock { 5L })
        val traceDir = tmp.resolve("trace")
        val trace = codexDayTrace(traceDir, meta)
        val frames = CopyOnWriteArrayList<String>()
        val drive = streamingDrive(tmp, log, trace, frames, voice)
        val spent = UpstreamFailed(
            FailureCause.Provider.Limited(Lift.At(RESET, firm = true, LiftSource.RESET_HEADER), LimitWindow.WEEKLY),
            FailureEvidence("usage_limit_reached", TOO_MANY_REQUESTS),
            layers = 1,
            planLimit = PlanLimit("seven_day", RESET.epochSecond),
        )
        try {
            TurnKnownEnd(provider, log, telemetry, HeadHealthCounters()).emitFailed(drive, spent)
        } finally {
            drive.slot.release()
        }

        val frame = frames.single { it.startsWith("event: error") }
        val said = Json.parseToJsonElement(frame.substringAfter("data: ").trim()).jsonObject
            .getValue("error").jsonObject.getValue("message").jsonPrimitive.content
        val instant = LocalTimeText(ZoneId.of(TOKYO)).at(RESET.epochSecond)
        assertTrue(instant in said && "JST" in said, "the reset is named as Tokyo reads it, $instant: $said")
        assertTrue(AsyncFileIo.drain())
        val record = Json.parseToJsonElement(Files.readAllLines(traceDir.resolve(CODEX_DAY_FILE)).last()).jsonObject
        assertEquals("error:plan-limit", record.getValue("outcome").jsonPrimitive.content)
        assertEquals(said.removePrefix("[splice] "), record["failure_sentence"]?.jsonPrimitive?.content)
    }

    /** A streaming drive tracing into [trace], whose emitter speaks in [voice] and writes its frames to [frames]. */
    private suspend fun streamingDrive(
        tmp: Path,
        log: LogSink,
        trace: TurnTrace?,
        frames: MutableList<String>,
        voice: TurnVoice,
    ): TurnDrive {
        val emitter = SseEmitterFactory().create(
            write = { frames.add(it) },
            model = meta.route.originalModel,
            usagePayload = { buildJsonObject { } },
            streaming = StreamWiring(contentReached = { false }),
            voice = voice,
        )
        return solDrive(emitter, tmp.resolve("compact.jsonl"), log, meta, trace = trace, voice = voice)
    }
}
