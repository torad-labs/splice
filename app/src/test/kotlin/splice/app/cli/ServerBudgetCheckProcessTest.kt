// `splice check-config` on a daily budget no spending can reach, run as the installed command runs it: a child JVM on
// the app's main class. TOML spells `inf` and `nan` as numbers, and a server that blocks at such a budget blocks nobody.
package splice.app.cli

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import splice.app.daemon.CONFIG_REFUSED_EXIT
import splice.core.testing.TestPorts
import java.nio.file.Files
import java.nio.file.Path

class ServerBudgetCheckProcessTest {
    private data class Ran(val exit: Int, val said: String)

    private fun checked(tmp: Path, daily: String): Ran {
        val home = Files.createDirectories(tmp.resolve("home"))
        val config = tmp.resolve("splice.toml")
        Files.writeString(
            config,
            """
            [server]
            listen = "127.0.0.1:${TestPorts.reserve()}"
            commands = ["box"]

            [providers.box]
            dialect = "openai-chat"
            base_url = "http://box.invalid/v1"
            local = false
            auth = { kind = "api-key", env = "BOX_KEY" }

            [[providers.box.models]]
            id = "demo-1"
            context_window = 200000

            [server.budgets]
            person_daily_usd = $daily
            action = "block"
            """.trimIndent() + "\n",
        )
        val said = tmp.resolve("check.out")
        val builder = ProcessBuilder(
            ProcessHandle.current().info().command().orElse("java"),
            "-Duser.home=$home",
            "-cp",
            System.getProperty("java.class.path"),
            "splice.app.MainKt",
            "check-config",
        ).directory(tmp.toFile()).redirectErrorStream(true).redirectOutput(said.toFile())
        builder.environment().apply {
            keys.removeIf { it.startsWith("SPLICE_") || it.startsWith("CLAUDEX_") || it.startsWith("XDG_") }
            put("HOME", home.toString())
            put("SPLICE_CONFIG", config.toString())
        }
        return Ran(builder.start().waitFor(), Files.readString(said))
    }

    @Test
    fun `a daily budget that is infinite or no number is refused, and an amount in dollars passes`(@TempDir tmp: Path) {
        for (daily in listOf("inf", "nan")) {
            val ran = checked(tmp, daily)
            assertEquals(CONFIG_REFUSED_EXIT, ran.exit, "$daily: ${ran.said}")
            assertTrue("budgets.person_daily_usd must be an amount in dollars" in ran.said, "$daily: ${ran.said}")
        }
        val amount = checked(tmp, "50")
        assertEquals(0, amount.exit, amount.said)
    }
}
