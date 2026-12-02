package splice.app.cli.status

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Test
import splice.app.control.FailedHeads
import splice.app.control.healthFor
import splice.app.control.readinessFor
import splice.daemonclient.DaemonProbe

/** The daemon's /health names each head it could not build, with why. Nov 30, 2026: `splice status` no longer reads
 *  these, since a head is not a row; a provider the gateway could not build is said from GET /api/gateway
 *  (GatewayStatusTest). The table tests that drew a failed head on its provider's row, or as a row of its own, were
 *  removed with that. */
class FailedHeadStatusTest {
    private val reason = "provider muse (auth muse-oauth) cannot use dialect anthropic-passthrough"

    @Test
    fun `health names each failed head with its reason, beside the unchanged count`() {
        val failed = object : FailedHeads {
            override fun invoke(): Int = 1
            override fun reasons(): Map<String, String> = mapOf("claude-muse" to reason)
        }
        val body = healthFor(emptyMap(), readinessFor(emptyMap(), failed, configuredHeads = 1)).json()
        val health = Json.parseToJsonElement(body).jsonObject

        assertEquals("1", health.getValue("failedHeads").jsonPrimitive.content)
        val named = health.getValue("failedHeadReasons").jsonObject.getValue("claude-muse")
        assertEquals(reason, named.jsonPrimitive.content)
        assertEquals(mapOf("claude-muse" to reason), DaemonProbe.parseHealth(body).heads.failedReasons)
    }

    @Test
    fun `a healthy boot carries no reasons object, so older readers see the old shape`() {
        val body = healthFor(emptyMap(), readinessFor(emptyMap(), configuredHeads = 0)).json()

        assertNull(Json.parseToJsonElement(body).jsonObject["failedHeadReasons"], body)
        assertEquals(emptyMap<String, String>(), DaemonProbe.parseHealth(body).heads.failedReasons)
    }
}
