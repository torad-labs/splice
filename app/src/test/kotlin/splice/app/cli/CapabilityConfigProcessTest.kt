// `splice check-config` run as the installed command runs it, over the tables of splice.toml its schema never sees
// (`[capabilities.*]`, `[modes.*]`), and over a provider key that goes with one dialect alone. What a person mistypes there is named on the terminal; none of it is dropped
// without a word or read as something else.
package splice.app.cli

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import splice.app.daemon.CONFIG_REFUSED_EXIT
import java.nio.file.Files
import java.nio.file.Path
import java.util.concurrent.TimeUnit

private val SELECTORS = listOf("SPLICE_", "CLAUDEX_", "XDG_", "CONTROL_")
private const val CHECK_SECONDS = 120L

private const val PROVIDER = """
[providers.demo]
dialect = "openai-chat"
base_url = "https://demo.invalid"
auth = { kind = "api-key", env = "DEMO_KEY" }

[door.selector_aliases]
"claude-one--" = "demo"

[heads.one]
provider = "demo"
port = 3101
discovery_prefix = "claude-one--"
pinned_model = "m"
"""

private const val WORKER = """{ kind = "mcp", server = "notes", tool = "brief" }"""

class CapabilityConfigProcessTest {
    private data class Ran(val exit: Int, val said: String)

    private fun check(root: Path, config: String): Ran {
        val home = Files.createDirectories(root.resolve("home"))
        val file = Files.writeString(root.resolve("splice.toml"), config)
        val output = root.resolve("check.out")
        val builder = ProcessBuilder(
            ProcessHandle.current().info().command().orElse("java"),
            "-Duser.home=$home",
            "-cp",
            System.getProperty("java.class.path"),
            "splice.app.MainKt",
            "check-config",
        ).directory(root.toFile()).redirectErrorStream(true).redirectOutput(output.toFile())
        builder.environment().apply {
            keys.removeIf { key -> SELECTORS.any(key::startsWith) }
            put("HOME", home.toString())
            put("SPLICE_CONFIG", file.toString())
        }
        val process = builder.start()
        try {
            assertTrue(process.waitFor(CHECK_SECONDS, TimeUnit.SECONDS), "check-config ran past $CHECK_SECONDS s")
        } finally {
            process.destroyForcibly()
        }
        return Ran(process.exitValue(), Files.readString(output))
    }

    private fun assertNames(ran: Ran, vararg wanted: String) {
        assertEquals(CONFIG_REFUSED_EXIT, ran.exit, ran.said)
        wanted.forEach { assertTrue(it in ran.said) { "\"$it\" is not said in:\n${ran.said}" } }
    }

    @Test
    fun `model_stamp is taken on a chat provider alone, and not beside slot affinity`(@TempDir root: Path) {
        val stamped = PROVIDER.replace("[door.selector_aliases]", "model_stamp = true\n\n[door.selector_aliases]")
        val clean = check(root, stamped)
        assertEquals(0, clean.exit, clean.said)
        val claude = stamped.replace("openai-chat", "anthropic-passthrough")
        check(root, claude).said.let { assertTrue("off: providers.demo (line 7): model_stamp goes only with dialect" in it, it) }
        val pinned = stamped.replace("model_stamp = true", "model_stamp = true\nquirks = { slot_affinity = true }")
        check(root, pinned).said.let { assertTrue("model_stamp does not go with quirks.slot_affinity" in it, it) }
    }

    @Test
    fun `an empty table of no capability key, a key written twice and a value TOML does not have are each named`(
        @TempDir root: Path,
    ) {
        val well = "$PROVIDER\n[capabilities.brief]\nmessage = \"Checking\"\ntimeout_s = 3_0\nworker = $WORKER\n"
        val clean = check(root, well)
        assertEquals(0, clean.exit, clean.said)

        val table = "$PROVIDER\n[capabilities.brief]\nmessage = \"Checking\"\nmessage = \"Again\"\n" +
            "color = \"\\u+063yan\"\ntimeout_s = 3__0\nwhen = { turn = \"first\" }\nwhen.thread = \"main\"\n" +
            "worker = $WORKER\n[capabilities.brief.typo]\n"
        assertNames(
            check(root, table),
            "message is written twice; keep one",
            "when is written twice; keep one",
            "color must be one of",
            "timeout_s must be a whole number",
            "typo is not a key a capability has",
        )

        val twice = WORKER.replace("tool =", "server = \"other\", tool =")
        assertNames(check(root, "$PROVIDER\n[capabilities.brief]\nworker = $twice\n"), "worker is required")
    }

    @Test
    fun `a root that is no table is named, for capabilities and for modes`(@TempDir root: Path) {
        assertNames(check(root, "capabilities = 42\n$PROVIDER"), "off: capabilities ")
        assertNames(check(root, "modes = 42\n$PROVIDER"), "off: modes ")
    }
}
