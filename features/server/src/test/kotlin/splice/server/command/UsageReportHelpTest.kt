// The ways `splice server usage report` groups by (docs/specs/server-mode.md, F5), as an operator meets them: each one
// the command's help names is one the running server takes, and each one the server takes is named by the help.
package splice.server.command

import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import splice.core.terminal.TerminalOutput
import splice.core.util.EnvReader
import splice.server.ServerRig
import splice.server.StandInHead
import java.net.URI
import java.net.http.HttpClient
import java.net.http.HttpRequest
import java.net.http.HttpResponse
import java.nio.file.Path

internal class UsageReportHelpTest {
    @TempDir lateinit var state: Path

    private val http = HttpClient.newHttpClient()
    private val rig = ServerRig()

    @AfterEach
    fun stop() {
        rig.close()
    }

    @Test
    fun `the help names every way the server groups a report, and no other`() {
        rig.open(state, listOf(StandInHead(1)), rig.config.copy(admins = listOf("ops@team.example")))
        val request = HttpRequest.newBuilder(URI.create("http://127.0.0.1:${rig.port}/server/api/usage?by=nothing"))
            .header("x-api-key", rig.keyFor("ops@team.example"))
        val refused = http.send(request.build(), HttpResponse.BodyHandlers.ofString()).body()
        val taken = checkNotNull(Regex("by must be one of ([a-z, -]+)").find(refused)) { refused }.groupValues[1]

        val said = StringBuilder()
        ServerCommand(TerminalOutput { }, TerminalOutput { said.appendLine(it) }, EnvReader { null }).run(emptyList())
        val named = checkNotNull(Regex("""--by ([a-z|-]+)]""").find(said)) { said }.groupValues[1]

        assertEquals(taken.split(", "), named.split('|'))
    }
}
