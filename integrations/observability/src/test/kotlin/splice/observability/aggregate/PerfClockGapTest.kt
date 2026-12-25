package splice.observability.aggregate

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import splice.core.perf.OutcomeTag
import splice.core.perf.observation.PerfEventKind

/** A sleeping computer stops the monotonic clock the recorder's intervals run on; the wall clock goes on. */
internal class PerfClockGapTest {
    @Test
    fun `after a sleep observations are filed at the time they happen and the time slept is a named gap`() {
        ObservationFixture().use { fixture ->
            fixture.recorder.emit(fixture.scope, PerfEventKind.GATE_STATE, mapOf("gate_limit" to 2.0))
            fixture.advance(31_000)
            fixture.wall += HOUR
            fixture.recorder.emit(fixture.scope, PerfEventKind.PROTOCOL_PROGRESS, mapOf("upstream_events" to 1.0))
            fixture.advance(1_000)
            fixture.recorder.emit(fixture.scope, PerfEventKind.CHECKPOINT)

            assertEquals(HOUR, fixture.points("upstream_events").single().fromMs)
            assertEquals(32_000L, fixture.points("gate_limit").sumOf { it.coveredMs })
            val coverage = fixture.accumulator.snapshot().coverage
            assertEquals(32_000L, coverage.observedMs)
            val gap = coverage.issues.single()
            assertEquals(PERF_CLOCK_GAP, gap.code)
            assertEquals(31_000L to HOUR + 31_000L, gap.fromMs to gap.untilMs)
        }
    }

    @Test
    fun `a sleep longer than the recorder holds minutes marks nothing after it`() {
        ObservationFixture().use { fixture ->
            fixture.recorder.emit(fixture.scope, PerfEventKind.GATE_STATE, mapOf("gate_limit" to 2.0))
            fixture.advance(1_000)
            fixture.wall += 3 * HOUR
            fixture.recorder.emit(fixture.scope, PerfEventKind.CHECKPOINT)
            fixture.advance(2 * MINUTE)
            fixture.recorder.emit(fixture.scope, PerfEventKind.CHECKPOINT)

            val after = 3 * HOUR + MINUTE
            val issues = fixture.accumulator.snapshot().coverage.issues
            assertTrue(issues.isNotEmpty(), "the sleep left no trace")
            assertTrue(issues.none { it.overlaps(after, after + MINUTE) }, issues.toString())
        }
    }

    @Test
    fun `usage that arrives after a sleep belongs to the minute its request ended in`() {
        ObservationFixture().use { fixture ->
            val request = fixture.recorder.request(fixture.scope, fixture.now, fixture.wall)
            fixture.advance(1_000)
            request.finish(OutcomeTag.OK.wire)
            fixture.wall += HOUR
            fixture.advance(1_000)
            assertTrue(request.usage(mapOf("output_tokens" to 2.0)))

            assertEquals(0L, fixture.points("output_tokens").single().fromMs)
        }
    }

    @Test
    fun `a pause between an arrival's two clock reads is not a sleep`() {
        ObservationFixture().use { fixture ->
            fixture.recorder.emit(fixture.scope, PerfEventKind.CHECKPOINT)
            fixture.advance(6_000)
            fixture.recorder.request(fixture.scope, 1_000, fixture.wall)
            fixture.recorder.emit(fixture.scope, PerfEventKind.CHECKPOINT)

            val snapshot = fixture.accumulator.snapshot()
            assertEquals(6_001L, snapshot.untilMs)
            assertTrue(snapshot.coverage.issues.none { it.code == PERF_CLOCK_GAP }, snapshot.coverage.issues.toString())
        }
    }
}

private const val MINUTE = 60_000L
private const val HOUR = 60 * MINUTE
