// NEW: console review 2026-09-24 — /api/usage's warn reads the head's plan windows through the
// payload's clock. The console's rule bar said "no head reports a limit" while claudex held 50% of
// its 7d window, because warn had only ever read ratelimit token headers.
package splice.usage.quota

import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Test
import splice.core.usage.QuotaView
import splice.core.usage.QuotaWindowView

class UsageWarnPayloadTest {
    private val nowS = USAGE_NOW_MS / 1_000

    /** V4-396: a window read a minute ago, so /api/usage treats it as current. */
    private fun fresh(usedPct: Int, resetsAt: Long) = QuotaWindowView(usedPct, resetsAt, observedAt = nowS - 60)

    @Test
    fun `a subscription head's warn speaks for its fullest live plan window`() {
        val usage = usageOf("claudex", QuotaView(fresh(10, nowS + 600), fresh(99, nowS + 86_400), "max"))
        val warn = usage.getValue("warn").jsonObject.mapValues { (_, value) -> value.jsonPrimitive.content }
        assertEquals("critical", warn["level"])
        assertEquals("99", warn["pct"])
        assertEquals("quota_7d", warn["source"])
    }
}
