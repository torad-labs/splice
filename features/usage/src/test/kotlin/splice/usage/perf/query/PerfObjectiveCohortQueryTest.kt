package splice.usage.perf.query

import kotlinx.serialization.json.jsonObject
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Test
import splice.core.perf.observation.PerfAggregateSnapshot
import splice.core.perf.observation.PerfObjectiveSet
import splice.core.util.JsonScalars
import splice.storage.io.PerfWorkBudget
import splice.usage.perf.PerfRowsSource

class PerfObjectiveCohortQueryTest {
    private val objective = PerfObjectiveSet("fast", "r1", completionMs = 100.0)
    private val query = PerfQuery(0, 60_000, source = "live", objectiveId = "fast")

    @Test
    fun `unknown named cohort never broadens while direct explicit objective remains supported`() {
        service(null).use { service ->
            val missing = service.summary(query)
            assertEquals("error", JsonScalars.str(missing, "status"))
            PerfWorkBudget.release(missing)
            val direct = service.summary(
                query.copy(
                    objectiveId = null,
                    objective = objective,
                    filters = mapOf("model" to "selected"),
                ),
            )
            assertEquals("2", JsonScalars.str(direct.getValue("counts").jsonObject, "arrivals"))
            PerfWorkBudget.release(direct)
        }
    }

    private fun service(cohort: Map<String, String>?): PerfQueryService = PerfQueryService(object : PerfQuerySources {
        override fun heads(): Set<String> = setOf("h")
        override fun rows(head: String): PerfRowsSource? = null
        override fun objective(id: String): PerfObjectiveSet = objective
        override fun objectiveCohort(id: String): Map<String, String>? = cohort
        override fun objectiveSelection(id: String): PerfObjectiveSelection? =
            cohort?.let { PerfObjectiveSelection(objective, it) }
        override fun live(): PerfAggregateSnapshot = TwoModelMinute.live
    })
}
