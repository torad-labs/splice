// NEW: V4-112 — one of the two BEHAVIOUR changes the widened-wall burn-down in :app made, pinned so
// it cannot silently revert.
//   kt-json-scalars-single-source: `(x as? JsonPrimitive)?.content` reads a JSON `null` back as the
//   four characters n-u-l-l, so an endpoint whose /models row carries {"id": null} used to publish a
//   model literally named "null" into `splice add`'s listed-model check. JsonScalars filters JsonNull,
//   so that row is now absent instead of fictional.
package splice.onboarding

import kotlinx.coroutines.runBlocking
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import splice.core.config.UserHome
import splice.core.terminal.TerminalOutput
import splice.core.util.EnvReader
import splice.daemonclient.BoundDaemon
import splice.topology.TopologyLoader
import java.nio.file.Files
import java.nio.file.Path

private const val HTTP_OK = 200

class AddModelsNullIdTest {

    private val env = EnvReader { name -> if (name == "FW_API_KEY") "k" else null }

    /** Every line the add and its checks printed. */
    private val said = mutableListOf<String>()
    private val terminal = TerminalOutput { said += it }

    private fun command(routes: Map<String, String>): AddCommand {
        val http = AddHttp { method, url, _, _ -> routes["$method $url"]?.let { AddHttpReply(HTTP_OK, it) } }
        return AddCommand(
            output = terminal,
            errors = terminal,
            checks = AddChecks(terminal, http),
            ports = AddPorts(
                login = { _, _, _ -> true },
                restart = { true },
                daemonStatus = { BoundDaemon.Free },
                prompt = { _, default -> default },
            ),
        )
    }

    // GOOD TEST: it caught a real mistake (Nov 28 to Dec 28, 2026).
    @Test
    fun `a models row whose id is JSON null is absent, not a model called null`(@TempDir home: Path) =
        UserHome.within(home) {
            val config = TopologyLoader.configPath(env)
            TopologyLoader.loadOrMaterialize(config)
            val before = Files.readString(config)
            val routes = mapOf(
                "GET http://localhost:1/v1" to "{}",
                "GET http://localhost:1/v1/models" to """{"data":[{"id":null},{"id":"other"}]}""",
            )
            val args = listOf(
                "api-key",
                "--name",
                "fw",
                "--base-url",
                "http://localhost:1/v1",
                "--model",
                "m:1000",
                "--yes",
            )
            assertFalse(
                runBlocking { command(routes).add(args, env) },
                "the requested model is not listed, so nothing is written",
            )
            val printed = said.joinToString("\n")
            // The endpoint's list is echoed on the refusal. Before JsonScalars it read `[null, other]`.
            assertTrue(printed.contains("it lists [other]"), printed)
            assertFalse(printed.contains("it lists [null"), printed)
            assertEquals(before, Files.readString(config))
        }
}
