// NEW: V4-159 — the team member `checks` field (TeamsEconomics.kt, features/sessions) reduces every
// perf-row outcome tag to pass/fail with OutcomeTags.isClean (splice.sessions.http.TeamsEconomics:
// `checksOf`). That reduction is only correct while OK's wire spelling is unique in the vocabulary;
// this proves it here, in core where the vocabulary is declared, so a future tag added to
// OutcomeTag.kt cannot silently collide with "ok" and turn a real failure into a reported pass
// without a red test naming it.
package splice.core.perf

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Test

class OutcomeTagChecksTest {

    @Test
    fun `stopped tags are not failures and unfamiliar endings remain failures`() {
        val wires = OutcomeTag.entries.map { it.wire }
        assertEquals(wires.distinct(), wires, "two endings share one spelling, so a reader cannot tell them apart")
        OutcomeTag.entries.forEach { tag ->
            val clean = tag == OutcomeTag.OK || tag == OutcomeTag.EMPTY_MESSAGE
            val stopped = tag == OutcomeTag.CLIENT_ABORT
            assertReads(tag.wire, stopped = stopped, clean = clean, failed = !clean && !stopped)
        }
        assertReads("error:stopped", stopped = true, clean = false, failed = false)
        assertReads("?", stopped = false, clean = false, failed = false)
        listOf("error:new-ending", "failure:new-ending").forEach { tag ->
            assertReads(tag, stopped = false, clean = false, failed = true)
        }
    }

    private fun assertReads(tag: String, stopped: Boolean, clean: Boolean, failed: Boolean) {
        assertEquals(stopped, OutcomeTags.isStopped(tag), tag)
        assertEquals(clean, OutcomeTags.isClean(tag), tag)
        assertEquals(failed, OutcomeTags.isFailed(tag), tag)
    }
}
