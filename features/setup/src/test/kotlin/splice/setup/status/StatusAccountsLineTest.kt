package splice.setup.status

import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.addJsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonArray
import kotlinx.serialization.json.putJsonObject
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import splice.accounts.pool.AccountPoolJson
import splice.accounts.pool.HeadAccountPoolView
import splice.accounts.pool.HeadAccountQuota
import splice.accounts.pool.HeadAccountSwitchView
import splice.accounts.pool.HeadAccountView
import splice.accounts.pool.HeadAccountWindow
import splice.core.GATEWAY_VERSION
import splice.core.config.UserHome
import splice.core.util.EnvReader
import splice.daemonclient.HealthHeads
import splice.daemonclient.HealthProbe
import splice.daemonclient.HealthView
import splice.daemonclient.gateway.GatewayLineup
import splice.daemonclient.gateway.GatewayProvider
import splice.daemonclient.gateway.GatewayRead
import splice.daemonclient.gateway.GatewaySource
import splice.diagnostics.doctor.accounts.AccountPoolRead
import splice.diagnostics.doctor.accounts.JdkAccountPoolRead
import splice.diagnostics.probe.LocalRuntimeReach
import splice.setup.TestHost
import splice.upstream.transport.LocalHttp
import java.io.ByteArrayOutputStream
import java.io.PrintStream
import java.nio.file.Path

/** Spec section 11: `splice status` names the account a provider's pool is on, its last switch and the reason. */
class StatusAccountsLineTest {
    private val threeMinutesMs = 180_000L
    private val noHeads = HealthHeads(total = 0, ready = 0, failed = 0)

    // Nov 30, 2026: the pool is kept under claudex, the codex provider's books key, so its line names the provider
    // alone; it named the head the pool was kept under.
    private val gateway = GatewaySource { _, _ ->
        val codex = GatewayProvider("codex", servedModels = 2, booksKey = "claudex")
        GatewayRead.Read(GatewayLineup(listOf(codex)))
    }

    @Test
    fun `status prints the selected account and the last switch with its reason`(@TempDir home: Path) {
        val view = HeadAccountPoolView(
            selectedLabel = "work",
            accounts = listOf(
                HeadAccountView("primary", primary = true, selected = false, available = false, plan = "plus"),
                HeadAccountView(
                    "work",
                    primary = false,
                    selected = true,
                    available = true,
                    plan = "pro",
                    quota = HeadAccountQuota(HeadAccountWindow(12.4), HeadAccountWindow(40.0)),
                ),
            ),
            lastSwitch = HeadAccountSwitchView(
                "primary",
                "work",
                "7d window exhausted",
                System.currentTimeMillis() - threeMinutesMs,
            ),
        )
        val status = StatusCommand(
            TestHost.out,
            TestHost.err,
            TestHost.jar,
            healthProbe = StatusHealthProbe { HealthProbe.Up(HealthView(GATEWAY_VERSION, heads = noHeads)) },
            accountPools = accounts(view),
            localRuntimes = LocalRuntimeReach(LocalHttp { _, _, _ -> null }),
            gateway = gateway,
        )

        val printed = UserHome.within(home) { printedBy { status.status(EnvReader { null }) } }

        val line = printed.lines().single { it.contains("on work") }
        assertTrue(line.contains("on work (1 of 2 open)"), line)
        val plain = line.replace(Regex("\u001B\\[[0-9;]*m"), "").trimStart()
        assertTrue(plain.startsWith("accounts  codex on work"), line)
        assertTrue(line.contains("switched from primary to work 3m ago: 7d window exhausted"), line)
        // the line that names the console says the word too ("opens accounts, models and usage"), so a provider's
        // line is told by where the word stands; the head the pool is kept under is not named
        val lines = printed.lines().count { it.trimStart().startsWith("accounts") }
        assertEquals(1, lines, "one line per pooled provider")
        assertFalse(line.contains("claudex"), line)
    }

    @Test
    fun `status names the pin on a pinned provider`(@TempDir home: Path) {
        val view = HeadAccountPoolView(
            selectedLabel = "work",
            accounts = listOf(
                HeadAccountView("primary", primary = true, selected = false, available = true, plan = "plus"),
                HeadAccountView("work", primary = false, selected = true, available = true, plan = "pro"),
            ),
            lastSwitch = null,
            pinnedLabel = "work",
        )
        val status = StatusCommand(
            TestHost.out,
            TestHost.err,
            TestHost.jar,
            healthProbe = StatusHealthProbe { HealthProbe.Up(HealthView(GATEWAY_VERSION, heads = noHeads)) },
            accountPools = accounts(view),
            localRuntimes = LocalRuntimeReach(LocalHttp { _, _, _ -> null }),
            gateway = gateway,
        )

        val printed = UserHome.within(home) { printedBy { status.status(EnvReader { null }) } }

        val line = printed.lines().single { it.contains("on work") }
        assertTrue(line.contains("on work (2 of 2 open) · pinned to work"), line)
    }

    /** Exercise the same wire projection as status, including the provider's legacy books key. */
    private fun accounts(view: HeadAccountPoolView): AccountPoolRead {
        val roster = buildJsonObject {
            putJsonArray("accounts") {
                view.accounts.forEach { account ->
                    addJsonObject {
                        putJsonArray("heads") { add(JsonPrimitive("claudex")) }
                        put("label", account.label)
                        put("credential_present", account.credential.present)
                    }
                }
            }
            putJsonObject("head_pools") {
                putJsonObject("claudex") { AccountPoolJson().write(this, view) }
            }
        }
        return AccountPoolRead { _, _ -> JdkAccountPoolRead().parsed(roster.toString()) }
    }

    private fun printedBy(block: () -> Unit): String {
        val saved = System.out
        val captured = ByteArrayOutputStream()
        System.setOut(PrintStream(captured, true, Charsets.UTF_8))
        try {
            block()
        } finally {
            System.setOut(saved)
        }
        return captured.toString(Charsets.UTF_8)
    }
}
