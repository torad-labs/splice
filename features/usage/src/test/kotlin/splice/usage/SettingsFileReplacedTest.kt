// budgets.json and alerts.json are served from memory while the file is the one that was read. Another file under the name
// is another file, whatever its modification time says: one put back from a copy keeps the time it had.
package splice.usage

import io.ktor.client.request.get
import io.ktor.client.statement.bodyAsText
import io.ktor.server.routing.get
import io.ktor.server.routing.routing
import io.ktor.server.testing.ApplicationTestBuilder
import io.ktor.server.testing.testApplication
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import splice.storage.config.ConfigService
import splice.storage.config.StatePaths
import splice.usage.alerts.AlertRoutes
import splice.usage.alerts.AlertStore
import splice.usage.budgets.BudgetRoutes
import splice.usage.budgets.BudgetStore
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.StandardCopyOption
import java.nio.file.attribute.FileTime

private val SAME_TIME = FileTime.fromMillis(1_700_000_000_000L)

class SettingsFileReplacedTest {
    @TempDir
    lateinit var tmp: Path

    private val budgets: Path get() = tmp.resolve("budgets.json")
    private val alerts: Path get() = tmp.resolve("alerts.json")

    private fun ApplicationTestBuilder.serveSettings() {
        val budgetStore = BudgetStore(budgets)
        val alertStore = AlertStore(alerts)
        val budgetRoutes = BudgetRoutes({ budgetStore }, ConfigService(StatePaths(baseOverride = tmp.resolve("state"))))
        val alertRoutes = AlertRoutes({ alertStore })
        application {
            routing {
                get("/api/budgets") { budgetRoutes.read().send(call) }
                get("/api/alerts") { alertRoutes.read().send(call) }
            }
        }
    }

    private suspend fun ApplicationTestBuilder.read(path: String): String = client.get(path).bodyAsText()

    private fun budgetOf(head: String) = """{"budgets":[{"head":"$head","daily_usd":5.0,"action":"block"}]}"""

    private fun webhookTo(host: String) = """{"desktop":false,"webhook_url":"https://$host.example/hook"}"""

    /** Puts another file of the same length and the same modification time under [file]'s name, as a restore does. */
    private fun putInPlace(file: Path, text: String) {
        val restored = Files.writeString(tmp.resolve("restored"), text)
        Files.setLastModifiedTime(restored, SAME_TIME)
        Files.move(restored, file, StandardCopyOption.REPLACE_EXISTING)
    }

    @Test
    fun `a file put in place of the one read is read, though its modification time is the same`() = testApplication {
        serveSettings()
        putInPlace(budgets, budgetOf("claude"))
        putInPlace(alerts, webhookTo("first"))
        assertTrue("\"claude\"" in read("/api/budgets"))
        assertTrue("first.example" in read("/api/alerts"))

        putInPlace(budgets, budgetOf("openai"))
        putInPlace(alerts, webhookTo("other"))

        val budgetsNow = read("/api/budgets")
        assertTrue("\"openai\"" in budgetsNow && "\"claude\"" !in budgetsNow, budgetsNow)
        assertTrue("other.example" in read("/api/alerts"), "an alert must go to the webhook the file names")
    }

    @Test
    fun `a file changed while it was away is read when it is back at the same modification time`() = testApplication {
        serveSettings()
        val away = tmp.resolve("away")
        putInPlace(budgets, budgetOf("claude"))
        putInPlace(alerts, webhookTo("first"))
        read("/api/budgets")
        read("/api/alerts")

        for ((file, path, changed) in listOf(
            Triple(budgets, "/api/budgets", budgetOf("openai")),
            Triple(alerts, "/api/alerts", webhookTo("other")),
        )) {
            Files.move(file, away)
            val absent = read(path)
            assertFalse("claude" in absent || "first" in absent, "no file is no setting: $absent")
            Files.writeString(away, changed)
            Files.setLastModifiedTime(away, SAME_TIME)
            Files.move(away, file)
        }

        assertTrue("\"openai\"" in read("/api/budgets"))
        assertTrue("other.example" in read("/api/alerts"))
    }
}
