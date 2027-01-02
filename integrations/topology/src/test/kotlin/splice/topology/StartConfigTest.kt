// A start leaves out only the part of splice.toml each finding names, says why with its line and never with a value,
// and runs the rest. What still stops it: a file no line of which can be trusted, and the port or folder splice is
// found by. Every case is a pair: what is held back, and the near-identical file or part that goes through.
package splice.topology

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNotNull
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import splice.core.topology.SwitchedOff
import splice.core.topology.Topology
import splice.core.util.SafeFailureText
import splice.core.util.TopologyRefusal
import java.nio.file.Files
import java.nio.file.Path

private const val SECRET = "OPERATOR_VALUE_MUST_NOT_LEAVE_FILE"
private const val NOT_DECLARED = "is not declared under [providers]"

class StartConfigTest {
    @TempDir
    lateinit var root: Path

    private val provider = """
        [providers.demo]
        dialect = "openai-chat"
        base_url = "https://demo.invalid"
        auth = { kind = "api-key", env = "DEMO_KEY" }
        [providers.demo.extra_headers]
        x_probe = "$SECRET"
    """

    private fun head(key: String, port: Int, on: String = "demo", more: String = "") = """
        [heads.$key]
        provider = "$on"
        port = $port
        discovery_prefix = "claude-$key--"
        pinned_model = "m"
        $more
    """

    private fun other(key: String, more: String = "") = """
        [providers.$key]
        dialect = "openai-chat"
        base_url = "https://$key.invalid"
        auth = { kind = "api-key", env = "OTHER_KEY" }
        $more
    """

    /** [text] one statement a line, without the indentation the tables above are written with. */
    private fun config(text: String): Path = root.resolve("splice.toml").also { file ->
        Files.writeString(file, text.trim().lines().joinToString("\n") { it.trimStart() } + "\n")
    }

    private fun start(text: String): Topology = TopologyLoader.loadForBoot(config(text)).topology

    private fun stopped(text: String): String {
        val path = config(text)
        return SafeFailureText.render(
            assertThrows(TopologyRefusal::class.java) { TopologyLoader.loadForBoot(path) },
        )
    }

    private fun parts(topology: Topology): List<String> = topology.off.map(SwitchedOff::part)

    private fun said(topology: Topology): String = topology.off.joinToString("\n") { it.text() }

    @Test
    fun `a provider whose certificate file is gone is off and the one beside it serves`() {
        val work = other("work", "ca_file = \"/nope.pem\"")
        val started = start(provider + work)

        assertEquals(setOf("demo"), started.providers.keys, "a provider that is off is absent, so nothing contacts it")
        assertEquals(listOf("providers.work"), parts(started))
        val why = "providers.work is off (line 12): ca_file names a file that does not exist"
        assertTrue(said(started).startsWith(why), said(started))
        assertTrue(started.declaresProvider("work"), "a reference to it is no mistake")
        assertFalse(started.declaresProvider("wrok"))
        assertTrue(started.offReason("work").orEmpty().endsWith("(splice.toml line 12)"), said(started))
        assertNull(started.offReason("demo"))
        val declared = TopologyLoader.loadForBoot(config(provider + work)).declared
        assertEquals(setOf("demo", "work"), declared.providers.keys, "a later edit is compared with what is declared")
    }

    @Test
    fun `a head on an undeclared provider is off by its line, and the head beside it keeps the port both name`() {
        val started = start(provider + head("one", 3101, on = SECRET) + head("two", 3101))

        assertEquals(setOf("two"), started.heads.keys, "a part that is off holds no port from another")
        assertEquals(listOf("heads.one"), parts(started))
        assertTrue(said(started).contains("heads.one is off (line 9)"), said(started))
        assertTrue(said(started).contains(NOT_DECLARED), said(started))
        assertFalse(said(started).contains(SECRET), "the text a person wrote never reaches the notice")
    }

    @Test
    fun `a head goes off with its provider and says so`() {
        val work = other("work", "ca_file = \"/nope.pem\"")
        val started = start(provider + work + head("claude-work", 3101, on = "work") + head("demo", 3102))

        assertEquals(setOf("demo"), started.heads.keys)
        assertEquals(listOf("providers.work", "heads.claude-work"), parts(started))
        assertTrue(started.offReason("claude-work").orEmpty().startsWith("its provider work is off: ca_file"))
    }

    @Test
    fun `of two heads on one port the first in the file keeps it, and the control port keeps its own`() {
        val twice = start(provider + head("one", 3101) + head("two", 3101) + head("three", 3102))
        assertEquals(setOf("one", "three"), twice.heads.keys)
        assertTrue(said(twice).contains("heads.two is off (line 17): port 3101 is shared by one, two"), said(twice))

        val control = start("[daemon]\ncontrol_port = 3101\n" + provider + head("one", 3101) + head("two", 3102))
        assertEquals(setOf("two"), control.heads.keys)
        assertEquals(listOf("heads.one"), parts(control))
        assertEquals(3101, control.daemon.controlPort)
    }

    // A Projects folder is a display preference and never takes a head with it. A saved folder that is gone is reported
    // as not found by the projects read and its sessions fall back to the git-repo rule; only a relative entry, which
    // names no folder at all, is a finding, and that one line is left out.
    @Test
    fun `a Projects folder that does not exist starts, and a relative entry leaves out only its line`() {
        val overrides = provider + head("one", 3101) + "[heads.one.overrides]\n"
        val gone = start(overrides + "projectsFolders = \"${root.resolve("deleted-work")}\"")
        assertEquals(emptyList<String>(), parts(gone))

        val relative = start(overrides + "projectsFolders = \"work\"")
        assertEquals(setOf("one"), relative.heads.keys)
        val line = relative.off.single()
        assertEquals("heads.one.overrides.projectsFolders", line.part)
        assertTrue(line.text().contains("is left out (line "), line.text())
        assertFalse(line.inert, "it is a setting splice reads, so its line is not one to just remove")
    }

    @Test
    fun `a provider serves without an instruction file that cannot be read, and with it once it is there`() {
        val prompted = other("work", "system_prompt_file = \"team.md\"")
        val without = start(prompted)
        assertEquals(setOf("work"), without.providers.keys)
        assertNull(without.providers.getValue("work").systemPromptFile)
        assertTrue(said(without).contains("(line 5): its extra instructions are not sent"), said(without))

        Files.writeString(root.resolve("team.md"), "Be terse.\n")
        val with = start(prompted)
        assertEquals("team.md", with.providers.getValue("work").systemPromptFile)
        assertEquals(emptyList<String>(), parts(with))
    }

    // GOOD TEST: it caught a real mistake (Nov 28 to Dec 28, 2026).
    @Test
    fun `a project loses only its own instructions, by its line, whatever dots its folder has`() {
        Files.writeString(root.resolve("ok.md"), "Be terse.\n")
        val started = start(
            """
            [projects."/home/me/my.app"]
            system_prompt_file = "gone.md"
            [projects."/home/me/other.app"]
            system_prompt_file = "${root.resolve("ok.md")}"
            """,
        )
        assertEquals(setOf("/home/me/other.app"), started.projects.keys.map { it.trim('"') }.toSet())
        val off = started.off.single()
        assertEquals("projects./home/me/my.app", off.part)
        assertNotNull(off.line, "a folder with dots keeps its line")
        assertTrue(off.reason.startsWith("its extra instructions are not sent: "), off.reason)
    }

    @Test
    fun `every wrong type and unknown key is listed at once with its line and no value`() {
        val typed = provider.replace("x_probe = \"$SECRET\"", "x_probe = { nested = \"$SECRET\" }")
        val wrong = head("one", 3101, more = "bogus_key = 1").replace("port = 3101", "port = true")
        val started = start(typed + wrong + other("beside"))

        assertEquals(setOf("beside"), started.providers.keys)
        val said = said(started)
        assertTrue(said.contains("providers.demo is off (line 6): extra_headers.x_probe expects quoted string"), said)
        assertTrue(said.contains("heads.one is off (line 10): port expects integer"), said)
        assertTrue(said.contains("heads.one.bogus_key is left out (line 13): is not a splice.toml setting"), said)
        assertFalse(said.contains(SECRET), "no value reaches the notice")
    }

    @Test
    fun `a roster written as an array of strings takes its head off before any decode`() {
        val started = start(provider + head("one", 3101, more = "models = [\"m\", \"n\"]") + head("two", 3102))
        assertEquals(setOf("two"), started.heads.keys)
        assertTrue(said(started).contains("must be an array of inline tables"), said(started))
        assertEquals(13, started.off.single().line)
    }

    @Test
    fun `a head that can never have a catalog is off, naming the key and a fix`() {
        val started = start(provider + head("one", 3101, more = "context_window = -1") + head("two", 3102))
        assertEquals(setOf("two"), started.heads.keys)
        assertTrue(said(started).contains("context_window must be positive; correct the value"), said(started))
    }

    @Test
    fun `a missing required key takes off the one provider that lacks it, by name`() {
        val started = start(provider + "[providers.work]\ndialect = \"openai-chat\"\nbase_url = \"https://w.invalid\"")
        assertEquals(setOf("demo"), started.providers.keys)
        val why = "providers.work is off (line 7): needs auth, which is not set"
        assertTrue(said(started).contains(why), said(started))
    }

    @Test
    fun `a broken table header stops the start with its line and none of the parser's text`() {
        val said = stopped("$provider\n[heads.one\nport = 3101")
        assertTrue(said.contains("splice.toml (line 8): the parser cannot read this line"), said)
        assertFalse(said.contains(SECRET), said)
        assertEquals(1, said.lines().count { "(line 8)" in it }, "it is said once: $said")

        val file = config("$provider\n# caf")
        Files.write(file, Files.readAllBytes(file).dropLast(1).toByteArray() + 0xE9.toByte())
        val reads = listOf<(Path) -> Unit>(
            { TopologyLoader.loadForBoot(it) },
            { TopologyLoader.loadOrMaterializeWithDigest(it) },
        )
        for (read in reads) {
            val refused = assertThrows(TopologyRefusal::class.java) { read(file) }
            assertEquals(listOf(8), refused.findings.map { it.line }, "a byte that is no UTF-8 stops every read")
        }
    }

    @Test
    fun `an open quote above the server's table stops the start, and an unquoted word takes one provider off`() {
        val work = other("work")
        val server = "[server]\nlisten = \"127.0.0.1:3199\"\ncommands = [\"demo\"]"
        val open = work.replace("dialect = \"openai-chat\"", "dialect = \"openai-chat")
        assertTrue(stopped(provider + open + server).contains("the parser cannot read this line"))

        val word = work.replace("dialect = \"openai-chat\"", "dialect = openai-chat")
        val started = start(provider + word)
        assertEquals(setOf("demo"), started.providers.keys)
        assertTrue(said(started).contains("providers.work is off (line 9): dialect cannot be read"), said(started))
    }

    // ktoml takes a lone quote inside an inline table for a value, so the file decodes, but cutting that provider out
    // would take the server's table along with nothing said.
    @Test
    fun `an open quote the parser takes stops a start that must leave something out, and closed it takes one off`() {
        val server = "[server]\nlisten = \"127.0.0.1:3199\"\ncommands = [\"demo\"]"
        fun work(header: String) = other("work", "ca_file = \"/nope.pem\"\nextra_headers = { x_probe = $header }")
        assertTrue(stopped(provider + work("\"") + server).contains("the parser cannot read this line"))

        val started = start(provider + work("\"v\"") + server)
        assertEquals(listOf("providers.work"), parts(started))
        assertTrue(started.server.declared, "the table after it still serves")
    }

    @Test
    fun `the control port and the state folder stop the start, and another daemon setting is only left out`() {
        assertTrue(stopped("[daemon]\ncontrol_port = true\n$provider").contains("daemon.control_port (line 2)"))
        assertTrue(stopped("[daemon]\nstate_dir = 7\n$provider").contains("daemon.state_dir (line 2)"))

        val started = start("[daemon]\nshow_reasonng = \"x\"\n$provider")
        assertEquals(setOf("demo"), started.providers.keys)
        val line = started.off.single()
        assertEquals("daemon.show_reasonng is left out (line 2)", line.text().substringBefore(':'))
        assertTrue(line.inert, "it sets nothing, so taking the line out changes nothing")
    }

    @Test
    fun `an unknown key in the server's table keeps that listener closed, since it could be a limit`() {
        val served = "[server]\nlisten = \"127.0.0.1:3199\"\ncommands = [\"demo\"]\n"
        val closed = start(provider + served + "admin_cidr = \"10.0.0.0/8\"")
        assertFalse(closed.server.declared)
        val why = "server is off (line 10): admin_cidr is not a splice.toml setting"
        assertTrue(said(closed).contains(why), said(closed))
        assertTrue(said(closed).contains("it could be a limit on who connects"), said(closed))
        assertEquals(setOf("demo"), closed.providers.keys)

        val table = start(provider + served + "[server.limts]\nrpm_per_person = 5")
        assertFalse(table.server.declared)
        assertTrue(said(table).contains("it could be a limit on who connects"), said(table))

        val open = start(provider + served)
        assertTrue(open.server.declared, said(open))
    }

    // Share mode is removed (1.0.0 is gateway mode only), so what is left of `[share]` is a finding. The rule this
    // test held before, that a server beside an enabled share opened neither, went with it: the keyed listener opens.
    @Test
    fun `a share table that had sharing on is off, saying what replaces it, and the server beside it opens`() {
        val served = "[server]\nlisten = \"127.0.0.1:3199\"\ncommands = [\"demo\"]\n"
        val both = start(provider + served + "[share]\nenabled = true\n")
        assertTrue(both.server.declared)
        assertNull(both.share, "nothing reads the table once it is left out")
        val line = both.off.single()
        assertEquals("share", line.part)
        assertFalse(line.inert, "it ran until this build, so a restart or an upgrade asks before leaving it out")
        val said = listOf("share is off (line ", "share mode is removed", "splice server key create", "splice join")
        assertTrue(said.all(line.text()::contains), line.text())
    }

    @Test
    fun `a mode whose switch cannot be read is off, and an entry for no provider leaves the mode as it was`() {
        val quoted = start("$provider\n[modes.visual]\non = \"false\"")
        assertEquals(false, quoted.modes.getValue("visual").on)
        assertTrue(said(quoted).startsWith("mode visual is off (line 9): on "), said(quoted))

        val stray = start("$provider\n[modes.visual]\non = true\nheads.gone = false")
        assertEquals(true, stray.modes.getValue("visual").on)
        assertEquals("modes.visual.heads.gone", stray.off.single().part)
        assertTrue(stray.off.single().setting)
    }

    @Test
    fun `a switch nobody can read is off, and an absent one keeps its default`() {
        val quoted = start("[daemon]\nmcp_share = \"false\"\nrefresh_prices = \"false\"\n$provider")
        assertEquals(false, quoted.daemon.mcpShare)
        assertEquals(false, quoted.daemon.refreshPrices)
        assertEquals(setOf("daemon.mcp_share", "daemon.refresh_prices"), parts(quoted).toSet())

        val absent = start(provider)
        assertNull(absent.daemon.mcpShare)
        assertNull(absent.daemon.refreshPrices)
    }

    @Test
    fun `while a line is left out nothing kept is deleted by a default, and a limit the file sets applies`() {
        val misspelled = start("[defaults]\nhistoryRetentonDays = \"400\"\n$provider")
        assertEquals("forever", misspelled.defaults["historyRetentionDays"])

        val set = start("[defaults]\nhistoryRetentionDays = \"400\"\nnonsense = \"1\"\n$provider")
        assertEquals("400", set.defaults["historyRetentionDays"])
        assertNull(start(provider).defaults["historyRetentionDays"], "a clean file changes nothing")
    }

    @Test
    fun `every finding is listed when the start stops, not only the one that stops it`() {
        val said = stopped("[daemon]\ncontrol_port = true\nnonsense = 1\n$provider")
        assertTrue(said.contains("daemon.control_port") && said.contains("daemon.nonsense"), said)
    }

    @Test
    fun `a clean file starts with nothing off`() {
        val loaded = TopologyLoader.loadForBoot(config(provider + head("one", 3101)))
        assertEquals(setOf("one"), loaded.topology.heads.keys)
        assertEquals(emptyList<String>(), parts(loaded.topology))
        assertEquals(loaded.declared, loaded.topology)
    }
}
