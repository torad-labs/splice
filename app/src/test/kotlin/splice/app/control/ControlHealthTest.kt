// 2026-08-12: /health's `ok` must mean "a turn can complete", not "heads are configured". The 91h
// wedge served {ok:true, readyHeads:4} for its whole duration because ok was a hardcoded literal.
// Pins: ok flips false ONLY for a head that is supposed to be running (F4 — a deliberately-stopped
// head must not page); stays a plain true (no stall array) when everything is live.
package splice.app.control

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Test

class ControlHealthTest {

    private fun managed(key: String, running: Boolean): ManagedHead = managedStandIn(StandInHead(key, up = running))

    private fun health(
        heads: Map<String, ManagedHead>,
        stalled: List<String>,
        failed: Int = 0,
    ) = healthFor(
        heads,
        readiness = readinessFor(heads, failedHeads = { failed }, turnPathStalled = { stalled }),
    )

    private fun ok(json: kotlinx.serialization.json.JsonObject) =
        json["ok"]?.jsonPrimitive?.content?.toBooleanStrictOrNull()

    @Test
    fun `a stalled RUNNING head flips ok false and names itself`() {
        val h = Json.parseToJsonElement(
            health(mapOf("codex" to managed("codex", running = true)), listOf("codex")).json(),
        ).jsonObject
        assertEquals(false, ok(h))
        assertEquals(listOf("codex"), h["turnPathStalled"]!!.jsonArray.map { it.jsonPrimitive.content })
    }

    @Test
    fun `a stalled STOPPED head does NOT page - deliberate stop is not an outage`() {
        // The probe marks a deliberately-stopped head stalled (its port refuses), but an operator
        // maintenance stop must never flip global ok:false. F4. Note the OTHER head is up: what
        // makes this benign is that the daemon can still serve, not merely that a head is down.
        val h = Json.parseToJsonElement(
            health(
                mapOf("codex" to managed("codex", running = false), "grok" to managed("grok", running = true)),
                listOf("codex"),
            ).json(),
        ).jsonObject
        assertEquals(true, ok(h), "a stopped head alongside a live one is intentional, not the wedge")
        assertNull(h["turnPathStalled"])
    }

    @Test
    fun `a configured daemon with nothing running cannot claim ok`() {
        // No recorded failure (the heads were stopped one by one) but zero capacity remains: a turn
        // cannot complete, so ok must not say it can.
        val h = Json.parseToJsonElement(
            health(mapOf("codex" to managed("codex", running = false)), emptyList()).json(),
        ).jsonObject
        assertEquals(false, ok(h))
    }
}
