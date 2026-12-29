// 2026-11-09 audit: a head refusing every request reads so where the operator looks: /health's refusingHeads, the
// heads route, and the status table's row. A head that admits carries nothing, and /health's ok and counts stay theirs.
package splice.app.control

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.boolean
import kotlinx.serialization.json.int
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.long
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import splice.app.control.api.HeadResolver
import splice.core.head.RefusingReading
import splice.daemonclient.gateway.GatewayLineup
import splice.daemonclient.gateway.GatewayProvider
import splice.setup.testing.StatusRows

private const val REASON = "claudex cannot carry top_k sampling for this request, so the turn was not sent"

private class RefusingHead(key: String, private val reading: RefusingReading?) : StandInHead(key) {
    override fun refusing(): RefusingReading? = reading
}

class RefusingHeadSurfacesTest {
    private val heads = listOf(
        RefusingHead("claudex", RefusingReading(REASON, 7, 1_000L)),
        RefusingHead("grok", null),
    ).associate { it.key to managedStandIn(it) }

    private val signals = signalsFor(heads)

    @Test
    fun `health names the refusing head with its reason, run and start, and keeps ok and its counts`() {
        val health = Json.parseToJsonElement(healthFor(heads, signals = signals).json(0L)).jsonObject
        val refusing = health.getValue("refusingHeads").jsonObject

        assertEquals(setOf("claudex"), refusing.keys)
        val run = refusing.getValue("claudex").jsonObject
        assertEquals(REASON, run.getValue("reason").jsonPrimitive.content)
        assertEquals(7, run.getValue("refusedInRow").jsonPrimitive.int)
        assertEquals(1_000L, run.getValue("sinceEpochMillis").jsonPrimitive.long)
        assertTrue(health.getValue("ok").jsonPrimitive.boolean)
        assertEquals(2, health.getValue("readyHeads").jsonPrimitive.int)
    }

    @Test
    fun `the heads route carries the run on the refusing head alone`() {
        val byKey: Map<String, JsonObject> = HeadResolver(heads, signals).headStatuses(0L)
            .associateBy { it.getValue("key").jsonPrimitive.content }

        val run = byKey.getValue("claudex").getValue("refusing").jsonObject
        assertEquals(REASON, run.getValue("reason").jsonPrimitive.content)
        assertNull(byKey.getValue("grok")["refusing"])
    }

    @Test
    fun `the status row of a refusing head's provider says so in place of ready`() {
        val lineup = GatewayLineup(
            listOf(GatewayProvider("p", servedModels = 1, booksKey = "claudex")),
        )

        val row = StatusRows()
            .lines(lineup, refusing = mapOf("claudex" to REASON))
            .single { it.contains("claudex") }

        assertTrue(row.contains("refusing every turn: $REASON"), row)
        assertFalse(row.contains("ready"), row)
    }
}
