// The daemon section's verdicts on what the gateway serves. Nov 30, 2026: an install is set up when the gateway serves
// a provider, and doctor reads that from the daemon's GET /api/gateway. The tests that pinned the per-head rows (each
// head's port probe, the heads/readyHeads/failedHeads counters, and "not set up yet: no heads configured") were
// removed with those rows: a head is not something doctor shows.
package splice.diagnostics.doctor

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import splice.daemonclient.HealthHeads
import splice.daemonclient.HealthProbe
import splice.daemonclient.HealthView
import splice.daemonclient.gateway.GatewayLineup
import splice.daemonclient.gateway.GatewayProvider
import splice.daemonclient.gateway.GatewayRead

class DoctorHeadChecksTest {

    private val checks = DoctorHeadChecks(DoctorRuntime())

    private val running = HealthProbe.Up(
        HealthView(version = "0.4.0", heads = HealthHeads(total = 2, ready = 1, failed = 1)),
    )

    private fun gatewayOn(read: GatewayRead) = DaemonSnapshot(port = 1, probe = running, gateway = read)

    @Test
    fun `a gateway serving providers is set up, and a provider it left out is said with its reason`() {
        val lineup = GatewayLineup(
            listOf(
                GatewayProvider("codex", servedModels = 3),
                GatewayProvider("deepseek", servedModels = 1),
                GatewayProvider("kimi", leftOut = "it is signed out; sign in with `splice login kimi`"),
            ),
        )
        val rows = checks.gatewayChecks(gatewayOn(GatewayRead.Read(lineup)))

        val summary = rows.single { it.name == "gateway" }
        assertEquals(CheckStatus.OK, summary.status, summary.toString())
        assertEquals("serves 4 model(s) from 2: codex, deepseek", summary.detail)
        val kimi = rows.single { it.name == "provider kimi" }
        assertEquals("left out: it is signed out; sign in with `splice login kimi`", kimi.detail)
        assertEquals(CheckStatus.INFO, kimi.status)
    }

    @Test
    fun `a provider the gateway could not start is a warning with the daemon's reason`() {
        val reason = "provider muse (auth muse-oauth) cannot use dialect anthropic-passthrough"
        val lineup = GatewayLineup(listOf(GatewayProvider("codex", servedModels = 3)), mapOf("muse" to reason))
        val rows = checks.gatewayChecks(gatewayOn(GatewayRead.Read(lineup)))

        val muse = rows.single { it.name == "provider muse" }
        assertEquals(CheckStatus.WARN, muse.status)
        assertEquals("not running: $reason", muse.detail)
        assertEquals(CheckStatus.OK, rows.single { it.name == "gateway" }.status)
    }

    @Test
    fun `a provider whose turns ran without a field is a warning naming it, and any other draws no row`() {
        val lineup = GatewayLineup(
            listOf(
                GatewayProvider("codex", servedModels = 3, leftOutFields = mapOf("tone" to 12L, "seed" to 1L)),
                GatewayProvider("deepseek", servedModels = 1),
            ),
        )
        val rows = checks.gatewayChecks(gatewayOn(GatewayRead.Read(lineup)))

        val codex = rows.single { it.name == "provider codex" }
        assertEquals(CheckStatus.WARN, codex.status, "the turns ran, so the report does not fail")
        assertTrue("without `tone` (12 turns), `seed` (1 turn): " in codex.detail, codex.detail)
        assertTrue(
            "leaveOutUnknownFields = \"false\" under [providers.codex.overrides] and run `splice restart`" in
                codex.detail,
            codex.detail,
        )
        assertEquals("splice upgrade", codex.fix)
        assertTrue(rows.none { it.name == "provider deepseek" }, rows.toString())
    }

    @Test
    fun `a configured provider without models needs diagnosis not another setup`() {
        val lineup = GatewayLineup(listOf(GatewayProvider("kimi", leftOut = "it is signed out")))
        val summary = checks.gatewayChecks(gatewayOn(GatewayRead.Read(lineup))).single { it.name == "gateway" }
        assertEquals(CheckStatus.INFO, summary.status)
        assertEquals("no local models available; check provider details", summary.detail)
        assertEquals("splice status", summary.fix)
    }

    @Test
    fun `what the gateway serves is unknown while the daemon is stopped, and when it cannot be read`() {
        val stopped = checks.gatewayChecks(DaemonSnapshot(port = 1, probe = HealthProbe.Down)).single()
        assertEquals(CheckStatus.INFO, stopped.status)
        assertEquals("unknown: daemon stopped", stopped.detail)

        val unread = checks.gatewayChecks(gatewayOn(GatewayRead.Unknown("the gateway is not open yet"))).single()
        assertEquals(CheckStatus.WARN, unread.status)
        assertEquals("unknown: the gateway is not open yet", unread.detail)
    }

    @Test
    fun `a running daemon whose heads failed draws no head row`() {
        val rows = checks.turnPath(DaemonSnapshot(port = 1, probe = running)) +
            checks.gatewayChecks(gatewayOn(GatewayRead.Read(GatewayLineup(emptyList()))))

        assertTrue(rows.none { it.name.startsWith("head") }, rows.toString())
        assertTrue(rows.none { "head(s)" in it.detail }, rows.toString())
    }
}
