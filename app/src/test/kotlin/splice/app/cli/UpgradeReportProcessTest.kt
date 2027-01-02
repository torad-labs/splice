// What a person reads about an upgrade, run as a process: a child JVM on the app's main class with HOME, the share
// dir, the state folder and splice.toml in a temp folder. The install is the two release links an upgrade leaves
// (`current` and `previous`). What is read is the exit code, the printed lines and the report on disk.
package splice.app.cli

import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import splice.core.json.SpliceJson
import java.nio.file.Files
import java.nio.file.Path
import java.util.concurrent.TimeUnit

private val SELECTORS = listOf("SPLICE_", "CLAUDEX_", "XDG_", "CONTROL_")
private const val RUN_SECONDS = 120L
private const val OLD = "9.9.8"
private const val NEW = "9.9.9"

class UpgradeReportProcessTest {

    private data class Ran(val exit: Int, val stdout: String)

    /** The links an upgrade from [OLD] to [NEW] leaves under the share dir. */
    private fun upgraded(tmp: Path) {
        val releases = Files.createDirectories(tmp.resolve("home/share/releases"))
        listOf(OLD, NEW).forEach { Files.createDirectories(releases.resolve(it)) }
        Files.createSymbolicLink(releases.resolve("current"), Path.of(NEW))
        Files.createSymbolicLink(releases.resolve("previous"), Path.of(OLD))
    }

    private fun splice(tmp: Path, vararg args: String): Ran {
        val home = Files.createDirectories(tmp.resolve("home"))
        val stdout = tmp.resolve("stdout")
        val builder = ProcessBuilder(
            ProcessHandle.current().info().command().orElse("java"),
            "-Duser.home=${Files.createDirectories(tmp.resolve("passwd-home"))}",
            "-cp",
            System.getProperty("java.class.path"),
            "splice.app.MainKt",
            "upgrade",
            *args,
        ).directory(tmp.toFile()).redirectOutput(stdout.toFile()).redirectError(tmp.resolve("stderr").toFile())
        builder.environment().apply {
            keys.removeIf { key -> SELECTORS.any(key::startsWith) }
            put("HOME", home.toString())
            put("SPLICE_SHARE_DIR", home.resolve("share").toString())
            put("SPLICE_BIN_DIR", home.resolve("bin").toString())
            put("SPLICE_STATE_DIR", tmp.resolve("state").toString())
            put("SPLICE_CONFIG", tmp.resolve("splice.toml").toString())
            put("SPLICE_RELEASE_BASE_URL", tmp.resolve("no-release").toUri().toString().trimEnd('/'))
            put("SPLICE_NONINTERACTIVE", "1")
        }
        val process = builder.start()
        try {
            assertTrue(process.waitFor(RUN_SECONDS, TimeUnit.SECONDS), "splice upgrade ran past $RUN_SECONDS s")
        } finally {
            process.destroyForcibly()
        }
        return Ran(process.exitValue(), Files.readString(stdout))
    }

    private fun json(ran: Ran): JsonObject = SpliceJson.ignoreUnknown.parseToJsonElement(ran.stdout).jsonObject

    @Test
    fun `an upgrade with nothing to move says so, keeps a report and shows the same report when asked`(
        @TempDir tmp: Path,
    ) {
        upgraded(tmp)
        val report = tmp.resolve("state/upgrade-report.json")

        val cared = splice(tmp, "--aftercare", "--auto")

        assertEquals(0, cared.exit, cared.stdout)
        assertTrue("nothing needed moving" in cared.stdout, cared.stdout)
        assertTrue(cared.stdout.lines().any { it.trim() == "report      $report" }, cared.stdout)

        val shown = splice(tmp, "--report", "--json")
        assertEquals(0, shown.exit, shown.stdout)
        val kept = json(shown)
        assertEquals(report.toString(), kept.getValue("path").jsonPrimitive.content)
        assertEquals(OLD, kept.getValue("from").jsonPrimitive.content)
        assertEquals(NEW, kept.getValue("to").jsonPrimitive.content)
        assertEquals(0, kept.getValue("changes").jsonArray.size)
        assertEquals(0, kept.getValue("waiting").jsonArray.size)

        // The plan before an upgrade and the report after it list the same changes.
        val plan = json(splice(tmp, "--check", "--json"))
        assertEquals(kept.getValue("changes"), plan.getValue("changes"))
        assertEquals(NEW, plan.getValue("installed").jsonPrimitive.content)

        // The same release's aftercare, run again, says it again and rewrites nothing.
        val before = Files.readString(report)
        val again = splice(tmp, "--aftercare", "--auto")
        assertTrue("nothing needed moving" in again.stdout, again.stdout)
        assertEquals(before, Files.readString(report))
    }

    @Test
    fun `a finding in the config that the upgrade does not move is in the plan, the printed lines and the report`(
        @TempDir tmp: Path,
    ) {
        upgraded(tmp)
        Files.writeString(tmp.resolve("splice.toml"), "[share]\nenabled = true\n")

        val plan = json(splice(tmp, "--check", "--json"))
        val waiting = plan.getValue("waiting").jsonArray.map { it.jsonPrimitive.content }
        assertEquals(1, waiting.size, waiting.toString())
        assertTrue(waiting.single().startsWith("share (line 1): "), waiting.single())
        assertEquals(0, plan.getValue("changes").jsonArray.size)

        val cared = splice(tmp, "--aftercare", "--auto")
        assertEquals(0, cared.exit, cared.stdout)
        assertTrue("nothing needed moving" in cared.stdout, cared.stdout)
        assertTrue("1 finding(s) in splice.toml that the upgrade does not move" in cared.stdout, cared.stdout)
        assertTrue(cared.stdout.lines().any { it.trim() == "- ${waiting.single()}" }, cared.stdout)
        assertTrue("`splice check-config --fix` offers each one's fix" in cared.stdout, cared.stdout)

        val shown = splice(tmp, "--report")
        assertEquals(0, shown.exit, shown.stdout)
        assertTrue(shown.stdout.startsWith("Upgrade from $OLD to $NEW, "), shown.stdout)
        assertTrue(shown.stdout.lines().any { it.trim() == "- ${waiting.single()}" }, shown.stdout)
    }

    @Test
    fun `asked for a report before any upgrade kept one, it says there is none and how to see a plan`(
        @TempDir tmp: Path,
    ) {
        val shown = splice(tmp, "--report")

        assertEquals(1, shown.exit, shown.stdout)
        assertTrue("no upgrade has kept a report on this machine yet" in shown.stdout, shown.stdout)
        assertTrue("`splice upgrade --check` prints what the next upgrade would change" in shown.stdout, shown.stdout)
    }

    @Test
    fun `a word beside --report or --check --json is refused with the usage`(@TempDir tmp: Path) {
        val ran = splice(tmp, "--report", "--now")

        assertEquals(1, ran.exit, ran.stdout)
        assertTrue("splice upgrade --check [--json] | splice upgrade --report [--json]" in ran.stdout, ran.stdout)
    }
}
