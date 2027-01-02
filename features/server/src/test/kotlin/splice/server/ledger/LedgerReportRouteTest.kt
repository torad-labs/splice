// The usage report an admin asks the listener for (docs/specs/server-mode.md, F5), over a ledger file that was already
// there when the server opened: a row from before 1970 is counted like any other, and a name with a line break in it
// stays in its own row of the markdown table.
package splice.server.ledger

import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import splice.server.ServerRig
import splice.server.StandInHead
import java.net.URI
import java.net.http.HttpClient
import java.net.http.HttpRequest
import java.net.http.HttpResponse
import java.nio.file.Files
import java.nio.file.Path

internal class LedgerReportRouteTest {
    @TempDir lateinit var state: Path

    private val http = HttpClient.newHttpClient()
    private val rig = ServerRig()

    @AfterEach
    fun stop() {
        rig.close()
    }

    /** One line of the ledger file: a turn of [person]'s at [at] that asked for [model], as JSON spells it. */
    private fun line(at: String, person: String, model: String = "team-model"): String =
        """{"at":"$at","person":"$person","device":"spk_test","command":"claude-team","model":"$model",""" +
            """"route":"messages","status":200,"outcome":"ok","prompt_tokens":1200,"duration_ms":40}""" + "\n"

    /** The lines of the report an admin's key reads with [query], from a server opened over a ledger of [rows]. */
    private fun report(query: String, vararg rows: String): List<String> {
        val folder = Files.createDirectories(state.resolve("server"))
        Files.writeString(folder.resolve("ledger.jsonl"), rows.joinToString(""))
        rig.open(state, listOf(StandInHead(1)), rig.config.copy(admins = listOf("ops@team.example")))
        val admin = rig.keyFor("ops@team.example")
        val request = HttpRequest.newBuilder(URI.create("http://127.0.0.1:${rig.port}/server/api/usage?$query"))
            .header("x-api-key", admin)
        val answer = http.send(request.build(), HttpResponse.BodyHandlers.ofString())
        assertEquals(200, answer.statusCode(), answer.body())
        return answer.body().lines()
    }

    @Test
    fun `a ledger whose first row is from before 1970 opens, and its rows are reported`() {
        val lines = report(
            "from=1969-01-01T00:00:00Z&to=1971-01-01T00:00:00Z&format=csv",
            line("1969-06-01T00:00:00Z", "ann@team.example"),
            line("1969-06-02T00:00:00Z", "bob@team.example"),
        )
        val counted = lines.drop(1).map { it.split(',').take(2) }
        assertEquals(listOf(listOf("ann@team.example", "1"), listOf("bob@team.example", "1")), counted)
    }

    @Test
    fun `a model name with line breaks and pipes in it is one row of the markdown table`() {
        val lines = report(
            "from=2026-11-16T00:00:00Z&to=2026-11-17T00:00:00Z&by=model&format=md",
            line("2026-11-16T14:00:00Z", "ann@team.example", model = """a\nb\r\nc\rd|e"""),
            line("2026-11-16T14:01:00Z", "ann@team.example", model = "plain"),
        )
        // The heading, the rule under it, and a row for each model.
        assertEquals(4, lines.size, lines.toString())
        assertEquals("""| a<br>b<br>c<br>d\|e | 1 | 0 | 0 | 1200 | 0 | 0 |  |  | 0 |""", lines[2])
        assertEquals("| plain | 1 | 0 | 0 | 1200 | 0 | 0 |  |  | 0 |", lines[3])
    }
}
