// The team server the `[server]` and pooled-upstream config tests share: one head served as `claude-team` on the
// provider `box`, and what `check-config` refuses of a file built on it.
package splice.topology

import org.junit.jupiter.api.Assertions.assertInstanceOf
import org.junit.jupiter.api.io.TempDir
import splice.core.topology.TopologyFinding
import java.nio.file.Path

internal const val TEAM_API_KEY = """{ kind = "api-key", env = "BOX_KEY" }"""

abstract class TeamServerConfigFixture {
    @TempDir lateinit var directory: Path

    /** The model row, with a label or without, and the head that pins it. */
    protected fun modelAndHead(labelled: Boolean = true): String =
        "[[providers.box.models]]\nid = \"team-model\"\n" +
            (if (labelled) "label = \"team-model\"\n" else "") +
            """
            context_window = 131072

            [heads.box]
            provider = "box"
            port = 3190
            discovery_prefix = "claude-box--"
            pinned_model = "team-model"
            [heads.box.claude]
            command = "claude-team"
            """.trimIndent() + "\n"

    /** A head served as `claude-team`, on a provider signing with [auth]. */
    protected fun head(
        dialect: String = "openai-chat",
        auth: String = TEAM_API_KEY,
        labelled: Boolean = true,
    ): String =
        """
        [providers.box]
        dialect = "$dialect"
        base_url = "http://127.0.0.1:8080/v1"
        auth = $auth
        """.trimIndent() + "\n\n" + modelAndHead(labelled)

    protected fun server(lines: String = "", commands: String = "\"claude-team\""): String =
        "[server]\nlisten = \"0.0.0.0:3443\"\ncommands = [$commands]\n$lines\n"

    /** The findings at or under [part], as `check-config` lists them. */
    protected fun refused(toml: String, part: String = "server"): List<TopologyFinding> {
        val read = ConfigFindings.read(toml, directory, configDir = directory)
        return assertInstanceOf(ConfigRead.Refused::class.java, read, read.toString()).findings
            .filter { it.path.startsWith(part) }
    }
}
