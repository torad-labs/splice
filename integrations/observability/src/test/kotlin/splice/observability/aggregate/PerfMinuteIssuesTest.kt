package splice.observability.aggregate

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Test
import splice.core.perf.OutcomeTag
import splice.core.perf.observation.PerfAggregateSnapshot
import splice.core.perf.observation.PerfEventKind
import splice.core.perf.observation.PerfLinks

/** What the recorder could not record belongs to the minute it happened in, and to no other. */
internal class PerfMinuteIssuesTest {
    @Test
    fun `a trouble in one minute marks neither a later answer nor a later page`() {
        ObservationFixture().use { fixture ->
            fixture.recorder.emit(
                fixture.scope,
                PerfEventKind.REQUEST_FINISHED,
                links = PerfLinks(requestId = "never-started"),
                outcome = OutcomeTag.OK.wire,
            )
            fixture.advance(2 * MINUTE)
            fixture.recorder.emit(fixture.scope, PerfEventKind.PROTOCOL_PROGRESS, mapOf("upstream_events" to 1.0))

            val trouble = fixture.accumulator.snapshot().coverage.issues.single()
            assertEquals("terminal_without_start", trouble.code)
            assertEquals(0L to MINUTE, trouble.fromMs to trouble.untilMs)
            val marked = writePages(fixture).associate { page ->
                page.fromMs to page.coverage.issues.map { issue -> issue.code }
            }
            assertEquals(mapOf(0L to listOf("terminal_without_start"), 2 * MINUTE to emptyList<String>()), marked)
        }
    }

    @Test
    fun `what a released minute lost is reported by the next page that is written, once`() {
        ObservationFixture().use { fixture ->
            val request = fixture.recorder.request(fixture.scope, fixture.now, fixture.wall)
            request.finish(OutcomeTag.OK.wire)
            writePages(fixture)
            fixture.advance(121 * MINUTE)
            assertFalse(request.usage(mapOf("output_tokens" to 2.0)))

            val failed = requireNotNull(fixture.accumulator.checkpointPage())
            fixture.accumulator.settleCheckpointPage(failed, durable = false)
            val written = writePages(fixture)

            assertEquals(listOf(0L to MINUTE), losses(failed))
            assertEquals(listOf(0L to MINUTE), written.flatMap { losses(it) })
        }
    }

    /** Every page still to be written, each one durable. */
    private fun writePages(fixture: ObservationFixture): List<PerfAggregateSnapshot> = generateSequence {
        fixture.accumulator.checkpointPage()?.also { fixture.accumulator.settleCheckpointPage(it, durable = true) }
    }.toList()

    private fun losses(page: PerfAggregateSnapshot): List<Pair<Long?, Long?>> =
        page.coverage.issues.filter { it.code == "late_observation_expired" }.map { it.fromMs to it.untilMs }
}

private const val MINUTE = 60_000L
