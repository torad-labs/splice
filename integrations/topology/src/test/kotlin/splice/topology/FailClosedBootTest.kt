// Fail-closed boot: a splice.toml with findings refuses to boot and lists ALL of them at once, each naming a key
// path and a line and never a value. A file that is fixed boots.
package splice.topology

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import splice.core.util.SafeFailureText
import splice.core.util.TopologyRefusal
import java.nio.file.Files
import java.nio.file.Path

private const val SECRET = "OPERATOR_VALUE_MUST_NOT_LEAVE_FILE"

class FailClosedBootTest {
    private fun config(root: Path, text: String): Path =
        root.resolve("splice.toml").also { Files.writeString(it, text.trimIndent() + "\n") }

    private val provider = """
        [providers.demo]
        dialect = "openai-chat"
        base_url = "https://demo.invalid"
        auth = { kind = "api-key", env = "DEMO_KEY" }
        [providers.demo.extra_headers]
        x_probe = "$SECRET"
    """

    @Test
    fun `two findings in one file are both listed with their lines and none of the values`(@TempDir root: Path) {
        val path = config(
            root,
            provider + """
            [heads.one]
            provider = "missing"
            port = 3101
            discovery_prefix = "claude-one--"
            pinned_model = "m"
            [heads.two]
            provider = "demo"
            port = 3101
            discovery_prefix = "claude-two--"
            pinned_model = "m"
            """,
        )

        val refusal = assertThrows(TopologyRefusal::class.java) { TopologyLoader.loadForBoot(path) }

        val said = SafeFailureText.render(refusal)
        assertTrue(said.contains("heads.one.provider (line 9)"), said)
        assertTrue(said.contains("heads.one.port (line 10)") && said.contains("heads.two.port (line 15)"), said)
        assertFalse(said.contains(SECRET), "no value reaches the refusal")
        assertTrue(refusal.findings.size >= 3, refusal.findings.toString())
    }

    @Test
    fun `a structural finding is answered alone, before the decode the roster would loop`(@TempDir root: Path) {
        val path = config(
            root,
            provider + """
            [heads.one]
            provider = "missing"
            port = 3101
            discovery_prefix = "claude-one--"
            pinned_model = "m"
            [heads.one]
            port = 3102
            """,
        )

        val refusal = assertThrows(TopologyRefusal::class.java) { TopologyLoader.loadForBoot(path) }

        val said = refusal.message.orEmpty()
        assertTrue(said.contains("is defined twice"), said)
        assertFalse(said.contains("not declared under"), "the decode never ran: $said")
    }

    // A Projects folder is a display preference and never stops splice. A saved folder that is
    // gone is reported as not found by the projects read and its sessions fall back to the git-repo rule; only a
    // relative entry, which names no folder at all, is a finding.
    @Test
    fun `a Projects folder that does not exist boots, and a relative entry is a finding`(@TempDir root: Path) {
        val head = provider + """
            [heads.one]
            provider = "demo"
            port = 3101
            discovery_prefix = "claude-demo--"
            pinned_model = "m"
            [heads.one.overrides]
            """
        val gone = config(root, head + "projectsFolders = \"${root.resolve("deleted-work")}\"")
        assertEquals(setOf("one"), TopologyLoader.loadForBoot(gone).topology.heads.keys)

        val relative = config(root, head + "projectsFolders = \"work\"")
        val refusal = assertThrows(TopologyRefusal::class.java) { TopologyLoader.loadForBoot(relative) }
        assertTrue(refusal.message.orEmpty().contains("heads.one.overrides.projectsFolders"), refusal.message)
    }

    /** The gateway builds a provider with its standing prompt, so a file it cannot read left the provider out of a
     *  daemon that started. */
    @Test
    fun `a provider's instruction file that cannot be read refuses boot, and one that reads boots`(
        @TempDir root: Path,
    ) {
        val prompted = provider.replace("dialect =", "system_prompt_file = \"team.md\"\n        dialect =")
        val path = config(root, prompted)

        val refusal = assertThrows(TopologyRefusal::class.java) { TopologyLoader.loadForBoot(path) }

        val said = refusal.message.orEmpty()
        assertTrue(said.contains("providers.demo.system_prompt_file (line 2)"), said)

        Files.writeString(root.resolve("team.md"), "Be terse.\n")
        assertEquals(setOf("demo"), TopologyLoader.loadForBoot(path).topology.providers.keys)
    }

    @Test
    fun `a fixed file boots`(@TempDir root: Path) {
        val path = config(
            root,
            provider + """
            [heads.one]
            provider = "demo"
            port = 3101
            discovery_prefix = "claude-demo--"
            pinned_model = "m"
            """,
        )

        val loaded = TopologyLoader.loadForBoot(path)

        assertEquals(setOf("one"), loaded.topology.heads.keys)
    }

    @Test
    fun `every wrong type and unknown key is listed at once with its line and no value`(@TempDir root: Path) {
        val path = config(
            root,
            provider.replace("x_probe = \"$SECRET\"", "x_probe = { nested = \"$SECRET\" }") + """
            [heads.one]
            provider = "demo"
            port = true
            discovery_prefix = "claude-one--"
            pinned_model = "m"
            bogus_key = 1
            """,
        )

        val refusal = assertThrows(TopologyRefusal::class.java) { TopologyLoader.loadForBoot(path) }

        val said = refusal.message.orEmpty()
        assertTrue(said.contains("providers.demo.extra_headers.x_probe (line 6)"), said)
        assertTrue(said.contains("heads.one.port (line 10)"), said)
        assertTrue(said.contains("heads.one.bogus_key (line 13): is not a splice.toml setting"), said)
        assertFalse(said.contains(SECRET), "no value reaches the refusal")
    }

    @Test
    fun `a roster written as an array of strings is refused before any decode`(@TempDir root: Path) {
        val path = config(
            root,
            provider + """
            [heads.one]
            provider = "demo"
            port = 3101
            discovery_prefix = "claude-one--"
            pinned_model = "m"
            models = ["m", "n"]
            """,
        )

        val refusal = assertThrows(TopologyRefusal::class.java) { TopologyLoader.loadForBoot(path) }

        val said = refusal.message.orEmpty()
        assertTrue(said.contains("must be an array of inline tables"), said)
        assertTrue(said.contains("(line 13)"), "the structural finding names its line: $said")
        assertFalse(said.contains("not declared under"), "the decode and its checks never ran: $said")
    }

    @Test
    fun `a syntax error names its line and withholds the parser text`(@TempDir root: Path) {
        val path = config(root, provider + "\n[heads.one\nport = 3101\n")

        val refusal = assertThrows(TopologyRefusal::class.java) { TopologyLoader.loadForBoot(path) }

        val said = refusal.message.orEmpty()
        assertTrue(said.contains("the parser cannot read this line"), said)
        assertTrue(said.contains("(line 8)"), said)
        assertFalse(said.contains(SECRET), said)
    }

    @Test
    fun `a head that can never have a catalog is a boot finding, naming the key and a fix`(@TempDir root: Path) {
        val path = config(
            root,
            provider + """
            [heads.one]
            provider = "demo"
            port = 3101
            discovery_prefix = ""
            pinned_model = "m"
            context_window = -1
            """,
        )

        val refusal = assertThrows(TopologyRefusal::class.java) { TopologyLoader.loadForBoot(path) }

        val said = refusal.message.orEmpty()
        assertTrue(said.contains("heads.one.context_window"), said)
        assertTrue(said.contains("must be positive; correct the value"), said)
    }

    @Test
    fun `an undeclared provider names the key and a fix without repeating what was written`(@TempDir root: Path) {
        val path = config(
            root,
            provider + """
            [heads.one]
            provider = "$SECRET"
            port = 3101
            discovery_prefix = "claude-one--"
            pinned_model = "m"
            """,
        )

        val refusal = assertThrows(TopologyRefusal::class.java) { TopologyLoader.loadForBoot(path) }

        val said = refusal.message.orEmpty()
        assertTrue(said.contains("heads.one.provider (line 9)"), said)
        assertTrue(said.contains("is not declared under [providers]"), said)
        assertFalse(said.contains(SECRET), "the text a person wrote never reaches the finding: $said")
    }
}
