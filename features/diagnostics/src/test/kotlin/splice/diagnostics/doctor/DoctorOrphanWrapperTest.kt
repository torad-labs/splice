// 2026-09-23: a command linked to OUR launch shim that no head claims. install.sh used to print a
// hardcoded "claudeor is stale, rm it" notice for ANY claudeor link to the shim — including one a
// topology still names (`command = "claudeor"`), where the rm deletes a working head. The question
// "does a head claim this name" is the topology's, so doctor asks it, for every name, and install.sh
// reads the answer from the doctor run it already ends with.
package splice.diagnostics.doctor

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import splice.client.wrap.WrapStateStore
import splice.client.wrap.WrappedHead
import splice.core.util.EnvReader
import splice.storage.config.InstallPaths
import splice.storage.retired.CommandRetirement
import splice.storage.retired.CommandRetirements
import splice.topology.TopologyLoader
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.attribute.PosixFilePermissions

class DoctorOrphanWrapperTest {

    @Test
    fun `a leftover from a removed head still warns beside the wrapped claude link`(@TempDir tmp: Path) {
        val bin = install(tmp, "claude", "claudeor", "claude-openrouter", "splice")
        val row = orphans(tmp, parsed(command = "claude-openrouter"), wrapped(tmp)).single()
        assertEquals(CheckStatus.WARN, row.status)
        assertTrue(row.detail.startsWith("'claudeor' → "), row.detail)
        assertEquals("rm ${bin.resolve("claudeor")}", row.fix, "one line safe to paste, no trailing note")
        assertEquals(FixKind.COMMAND, row.fixKind)
        assertTrue(row.detail.contains("or give that command a head again in the topology"), row.detail)
    }

    @Test
    fun `configured door commands and remote links are never flagged as orphans`(@TempDir tmp: Path) {
        install(tmp, "claude-splice", "my-door-cmd", "boxdoor", "claude-openrouter", "splice")
        val extra = "[door.commands.my-door-cmd]\nprovider = \"cloud\"\n\n" +
            "[remote.boxdoor]\nurl = \"http://devbox.lan:3097/boxdoor\"\n"
        assertEquals(emptyList<DoctorCheck>(), orphans(tmp, parsed(command = "claude-openrouter", extra = extra)))
    }

    // A retired command has no link on purpose (`splice claude retire`, and every plan `splice setup` connects).
    // Doctor failed it as "not linked"; then said it as retired. Nov 30, 2026: a head's launcher is not shown at all,
    // so this test, which pinned the retired row, was rewritten: no row names the command.
    // GOOD TEST: it caught a real mistake (Nov 28 to Dec 28, 2026).
    @Test
    fun `a retired command is neither failed as unlinked nor shown`(@TempDir tmp: Path) {
        install(tmp, "splice")
        val state = Files.createDirectories(tmp.resolve("state"))
        CommandRetirements(state).retire(
            CommandRetirement("openrouter", "claude-openrouter", "claude-openrouter--m1", backup = "b"),
        )
        val env = EnvReader { name ->
            mapOf(
                "SPLICE_SHARE_DIR" to tmp.resolve("share").toString(),
                "SPLICE_BIN_DIR" to tmp.resolve("bin").toString(),
                "SPLICE_STATE_DIR" to state.toString(),
            )[name]
        }
        val rows = DoctorInstallProbes(DoctorTestPorts.probes(), DoctorTestPorts.noJar)
            .installationChecks(parsed(command = "claude-openrouter"), env)
        assertTrue(rows.none { "claude-openrouter" in it.detail || it.notes.command == "claude-openrouter" }, "$rows")
        assertTrue(rows.none { it.name == "wrapper" && it.status == CheckStatus.FAIL }, "$rows")
    }

    @Test
    fun `a same-named link to anything but our shim is never named`(@TempDir tmp: Path) {
        val bin = install(tmp, "claude-openrouter", "splice")
        val foreign = Files.writeString(tmp.resolve("their-script"), "#!/bin/sh\n")
        Files.createSymbolicLink(bin.resolve("claudeor"), foreign)
        assertEquals(emptyList<DoctorCheck>(), orphans(tmp, parsed(command = "claude-openrouter")))
    }

    @Test
    fun `with no parsed topology no wrapper is judged an orphan`(@TempDir tmp: Path) {
        install(tmp, "claudeor", "splice")
        assertEquals(emptyList<DoctorCheck>(), orphans(tmp, DoctorTopology.Absent))
    }

    @Test
    fun `splice itself is never an orphan, and the key stands in for an absent command`(@TempDir tmp: Path) {
        install(tmp, "openrouter", "splice")
        assertEquals(emptyList<DoctorCheck>(), orphans(tmp, parsed(command = null)))
    }

    @Test
    fun `a bin dir that cannot be listed says the scan did not run, never none`(@TempDir tmp: Path) {
        val bin = install(tmp, "claudeor", "splice")
        val rows = try {
            Files.setPosixFilePermissions(bin, PosixFilePermissions.fromString("--x------"))
            DoctorInstallProbes(DoctorTestPorts.probes(), DoctorTestPorts.noJar)
                .installationChecks(parsed(command = "claude-openrouter"), env(tmp))
        } finally {
            Files.setPosixFilePermissions(bin, PosixFilePermissions.fromString("rwx------"))
        }
        val row = rows.single { it.detail.contains("could not be listed") }
        assertEquals(CheckStatus.WARN, row.status)
        assertTrue(row.detail.contains("were not checked"), row.detail)
    }

    private fun env(tmp: Path) = EnvReader { name ->
        mapOf(
            "SPLICE_SHARE_DIR" to tmp.resolve("share").toString(),
            "SPLICE_BIN_DIR" to tmp.resolve("bin").toString(),
        )[name]
    }

    /** The shim under share/ and each named command linked to it under bin/, as `install --all` leaves them. */
    private fun install(tmp: Path, vararg commands: String): Path {
        val shim = Files.createDirectories(tmp.resolve("share")).resolve("splice-launch")
        Files.writeString(shim, "const SPLICE_SHIM_VERSION = \"shim-test\";\n")
        val bin = Files.createDirectories(tmp.resolve("bin"))
        commands.forEach { Files.createSymbolicLink(bin.resolve(it), shim) }
        return bin
    }

    /** The prerequisite's own source, pointed at the same bin and share dirs the install probes scan. */
    private fun wrapped(tmp: Path) = DoctorProbes(
        runningJar = DoctorTestPorts.noJar,
        wrappedHead = WrappedHead(
            home = tmp,
            installPaths = InstallPaths(binOverride = tmp.resolve("bin"), shareOverride = tmp.resolve("share")),
            stateStore = WrapStateStore(file = tmp.resolve("state/claude-head-wrap.json")),
        ),
    )

    private fun orphans(tmp: Path, topology: DoctorTopology, probes: DoctorProbes = DoctorTestPorts.probes()) =
        DoctorInstallProbes(probes, DoctorTestPorts.noJar).installationChecks(topology, env(tmp))
            .filter { it.detail.contains("names no head in the topology") }

    private fun parsed(command: String?, extra: String = ""): DoctorTopology {
        val claude = if (command == null) "" else "[heads.openrouter.claude]\ncommand = \"$command\"\n"
        val toml = """
            [providers.cloud]
            dialect = "openai-chat"
            base_url = "https://openrouter.ai/api/v1"
            auth = { kind = "api-key", env = "K" }
            [[providers.cloud.models]]
            id = "m1"
            context_window = 8192

            [heads.openrouter]
            provider = "cloud"
            port = 3901
            discovery_prefix = "claude-openrouter--"
            pinned_model = "m1"

        """.trimIndent() + "\n" + claude + "\n" + extra
        return DoctorTopology.Parsed(TopologyLoader.parse(toml))
    }
}
