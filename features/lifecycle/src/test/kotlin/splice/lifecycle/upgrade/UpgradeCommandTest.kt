// `splice upgrade` (v0.4.0, FEATURES.md §5) against a fake share dir and a file:// release: a
// verified release lands in its own directory and the live jar repoints to it; a failed
// verification activates nothing; an edited wrapper is refreshed, saved and its diff printed; rollback
// repoints at the previous release; config and credentials are never touched.
package splice.lifecycle.upgrade

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.nio.file.Files
import java.nio.file.Path

internal class UpgradeCommandTest : UpgradeRig() {

    @Test
    fun `a version that is not a normalized SemVer segment never becomes a path`(@TempDir home: Path) {
        flatInstall(home)
        reportedVersion = "current"
        assertEquals(1, command(home, release(home)).upgrade(emptyList()))
        assertEquals(0, stagingDirs(home), "the staged candidate was discarded")
        assertEquals(emptySet<String>(), releaseDirs(home), "no directory named after the bad version line")
        reportedVersion = "9.9.9"
        assertEquals(1, command(home, release(home)).upgrade(listOf("--to", "../x")))
        assertFalse(Files.exists(home.resolve("share/x")), "--to never escaped releases/")
        assertEquals(0, stagingDirs(home), "a refused --to never fetched anything")
    }

    @Test
    fun `a verified release lands in its own directory, the live jar repoints, a pristine wrapper is refreshed`(
        @TempDir home: Path,
    ) {
        val intact = flatInstall(home)
        pristine(home)
        val (ok, out) = captured { command(home, release(home), supervised = true).upgrade(listOf("--to", "v9.9.9")) }
        assertTrue(ok, out)
        assertEquals("new-jar", read(home, "releases/9.9.9/splice.jar"))
        assertTrue(Files.isSymbolicLink(home.resolve("share/splice.jar")))
        assertEquals("new-jar", read(home, "splice.jar"))
        assertEquals(NEWER, read(home, "splice-launch"))
        assertFalse(Files.isSymbolicLink(home.resolve("share/splice-launch")), "the shim stays a real file")
        assertEquals("9.9.9", link(home, "current"))
        assertEquals(INSTALLED, link(home, "previous"))
        assertEquals("old-jar", read(home, "releases/$INSTALLED/splice.jar"), "the flat jar was recorded")
        assertEquals(1 to 0, unitRestarts to verbRestarts, "the active unit that names this jar was restarted")
        assertTrue(out.contains("serving 9.9.9"), out)
        assertTrue(calls.any { it.takeLast(2) == listOf("doctor", "--json") }, "doctor ran on the new jar")
        assertTrue(calls.none { it.first() == "gh" }, "a file:// base needs no gh")
        assertIntact(intact)
    }

    @Test
    fun `the class archive is recorded from the jar's permanent place and lands beside it`(@TempDir home: Path) {
        flatInstall(home)
        pristine(home)
        recordsArchive = true
        val (ok, out) = captured { command(home, release(home)).upgrade(listOf("--to", "v9.9.9")) }
        assertTrue(ok, out)
        val from = Path.of(read(home, "releases/9.9.9/splice.jsa"))
        assertTrue(from.endsWith("releases/9.9.9/splice.jar") && Files.exists(from), from.toString())
    }

    @Test
    fun `a failed checksum activates nothing and touches no config`(@TempDir home: Path) {
        val intact = flatInstall(home)
        val tampered = mapOf("splice.jar" to "tampered".toByteArray(), "splice-launch" to "x".toByteArray())
        val bad = release(home, sums = tampered)
        val (ok, out) = captured { command(home, bad).upgrade(listOf("--to", "v9.9.9")) }
        assertFalse(ok)
        assertTrue(out.contains("sha256 verification FAILED"), out)
        assertEquals("old-jar", read(home, "splice.jar"))
        assertFalse(Files.isSymbolicLink(home.resolve("share/splice.jar")))
        assertFalse(Files.exists(home.resolve("share/releases/9.9.9")))
        val leftovers = Files.list(home.resolve("share/releases")).use { entries ->
            entries.filter { it.fileName.toString().startsWith(".staging") }.count()
        }
        assertEquals(0, leftovers)
        assertEquals(0, unitRestarts + verbRestarts)
        assertIntact(intact)
    }

    /** An upgrade from an https base whose assets are the good release's, with gh in a given state. */
    private fun remoteUpgrade(home: Path, gh: FakeGh): Pair<Boolean, String> {
        flatInstall(home)
        pristine(home)
        val good = Path.of(java.net.URI(release(home)))
        val fake = UpgradeFetch { url -> Files.readAllBytes(good.resolve(url.substringAfterLast('/'))) }
        val remote = "https://example.invalid/releases/download/v9.9.9"
        val upgrade = command(home, remote, fetch = fake, gh = gh)
        return captured { upgrade.upgrade(emptyList()) }
    }

    // Goal (Oct 31: the release download does not belong on GitHub, and Cloudflare makes more sense):
    // with no SPLICE_RELEASE_BASE_URL, `splice upgrade` downloads every file of a release from splice.torad.ai/download,
    // the pinned version from its own folder and the newest stable from /latest, and nothing from github.com.
    @Test
    fun `with no override every download of an upgrade comes from splice torad ai`(@TempDir home: Path) {
        flatInstall(home)
        pristine(home)
        val good = Path.of(java.net.URI(release(home)))
        val asked = mutableListOf<String>()
        val fake = UpgradeFetch { url -> asked += url; Files.readAllBytes(good.resolve(url.substringAfterLast('/'))) }
        val upgrade = { args: List<String> -> command(home, "", fetch = fake, gh = FakeGh(auth = 1)).upgrade(args) }
        val (pinned, out) = captured { upgrade(listOf("--to", "v9.9.9")) }
        assertTrue(pinned, out)
        val fromPin = asked.all { it.startsWith("https://splice.torad.ai/download/v9.9.9/") }
        assertTrue(asked.isNotEmpty() && fromPin, "pinned: $asked")
        asked.clear()
        captured { upgrade(emptyList()) }
        val fromLatest = asked.all { it.startsWith("https://splice.torad.ai/download/latest/") }
        assertTrue(asked.isNotEmpty() && fromLatest, "latest: $asked")
    }

    @Test
    fun `a remote upgrade verifies sha256sums alone and never calls gh whether absent signed out or signed in`(
        @TempDir home: Path,
    ) {
        for (gh in listOf(FakeGh(auth = 127), FakeGh(auth = 1), FakeGh(auth = 0, verify = 1))) {
            calls.clear()
            val sub = Files.createDirectories(home.resolve("case-${gh.hashCode()}"))
            val (ok, out) = remoteUpgrade(sub, gh)
            assertTrue(ok, out)
            assertTrue(calls.none { it.first() == "gh" }, "upgrade must never invoke gh: $calls")
            assertTrue(out.contains("sha256 ok"), out)
            assertFalse(out.contains("attestation"), out)
            assertFalse(out.contains("provenance"), out)
            assertEquals("new-jar", read(sub, "splice.jar"))
        }
    }

    /** The shim is version-locked to the jar (the launch handshake), so an edited one is refreshed
     *  too — saved beside its release with the diff printed, never silently lost (review 2026-09-14). */
    @Test
    fun `an edited wrapper is refreshed, its copy saved and diff printed, and rollback repoints at previous`(
        @TempDir home: Path,
    ) {
        val intact = flatInstall(home, shim = PATCHED)
        pristine(home)
        val base = release(home)
        inflightAnswers = ArrayDeque(listOf(InflightRead.Count(2), InflightRead.Count(1), InflightRead.Count(0)))
        val (ok, out) = captured { command(home, base).upgrade(listOf("--to", "v9.9.9", "--wait")) }
        assertTrue(ok, out)
        assertTrue(out.contains("edited since") && out.contains("+echo patched"), out)
        assertEquals(NEWER, read(home, "splice-launch"), "the new release's shim is live")
        assertEquals(PATCHED, read(home, "releases/$INSTALLED/splice-launch.edited"), "the edit is saved")
        assertEquals(2, out.split("in flight").size - 1, "waited two polls for the turns in flight")
        val (back, out2) = captured { command(home, base).upgrade(listOf("--rollback", "--now")) }
        assertTrue(back, out2)
        assertEquals("old-jar", read(home, "splice.jar"))
        assertEquals(INSTALLED, link(home, "current"))
        assertEquals("9.9.9", link(home, "previous"))
        assertEquals(STOCK, read(home, "splice-launch"), "rollback activates that release's shim")
        assertEquals(PATCHED, read(home, "releases/$INSTALLED/splice-launch.edited"), "the saved edit stays")
        assertEquals(0 to 2, unitRestarts to verbRestarts, "no unit names this install's jar: the verb restarts")
        assertIntact(intact)
    }

    /** A flat install has no pristine shim: the live one is recorded with its jar and refreshed, so
     *  launches keep working and a rollback has a shim to copy (review 2026-09-14). */
    @Test
    fun `a flat install's shim is recorded, refreshed, and restored by rollback - review 2026-09-14`(
        @TempDir home: Path,
    ) {
        listOf(STOCK, PATCHED).forEachIndexed { index, shim ->
            val install = Files.createDirectories(home.resolve("case-$index"))
            val intact = flatInstall(install, shim)
            val base = release(install)
            val (ok, out) = captured { command(install, base).upgrade(listOf("--to", "v9.9.9", "--now")) }
            assertTrue(ok, out)
            assertEquals(NEWER, read(install, "splice-launch"))
            assertEquals(shim, read(install, "releases/$INSTALLED/splice-launch"))
            assertEquals(shim, read(install, "releases/$INSTALLED/splice-launch.edited"))
            assertTrue(out.contains("a flat install's live launcher is kept as splice-launch.edited"), out)
            assertTrue(out.contains("cannot tell whether it was edited"), out)
            val (back, backOut) = captured { command(install, base).upgrade(listOf("--rollback", "--now")) }
            assertTrue(back, backOut)
            assertEquals(shim, read(install, "splice-launch"))
            assertEquals(shim, read(install, "releases/$INSTALLED/splice-launch.edited"))
            assertIntact(intact)
        }
    }

    /** The restart is judged by what /health serves afterwards, never by an exit code: a unit whose
     *  file names the jar but is inactive does not own the daemon; a daemon still on the old version
     *  is named (review 2026-09-14). */
    @Test
    fun `an inactive unit takes the verb path, and a daemon still serving the old version is reported`(
        @TempDir home: Path,
    ) {
        flatInstall(home)
        pristine(home)
        unitActive = false
        val (ok, out) = captured { command(home, release(home), supervised = true).upgrade(listOf("--now")) }
        assertTrue(ok, out)
        assertEquals(0 to 1, unitRestarts to verbRestarts, "a loaded but inactive unit does not own the daemon")
        unitActive = true
        servingVersion = { "9.9.9" }
        val (back, out2) = captured {
            command(home, release(home), supervised = true).upgrade(listOf("--rollback", "--now"))
        }
        assertFalse(back, out2)
        assertTrue(out2.contains("still serves 9.9.9"), out2)
        assertEquals(
            "9.9.9",
            link(home, "current"),
            "a failed rollback puts the links back instead of leaving them flipped",
        )
        assertEquals(INSTALLED, link(home, "previous"))
    }

    /** The launcher can put the old release back before the upgrade has given up on the new one, and the old daemon
     *  then answers /health: the new release still failed, and auto-update must not install it again. */
    @Test
    fun `a release its launcher rolled back while the upgrade waited is recorded as refused`(@TempDir home: Path) {
        flatInstall(home)
        pristine(home)
        servingVersion = { at ->
            val current = at.resolve("share/releases/current")
            if (unitRestarts == 1 && link(at, "current") == "9.9.9") {
                Files.delete(current)
                Files.createSymbolicLink(current, Path.of(INSTALLED))
                Files.delete(at.resolve("share/releases/previous"))
            }
            link(at, "current")
        }
        val (ok, out) = captured { command(home, release(home), supervised = true).upgrade(listOf("--now")) }
        assertFalse(ok, out)
        assertTrue("9.9.9 kept crashing" in out, out)
        assertEquals(INSTALLED, link(home, "current"))
        assertTrue(UpgradeLayout(env(home, "")).rejected.has("9.9.9"), out)
    }

    /** Fail-closed boot: a splice.toml the candidate refuses ends the upgrade before anything is activated or
     *  restarted, with the candidate's whole list and the old release still the live one. */
    @Test
    fun `a candidate that refuses the config is not activated and nothing is restarted`(@TempDir home: Path) {
        flatInstall(home)
        pristine(home)
        configCheck = UpgradeExit(3, "splice: splice.toml has 1 finding: heads.one.provider (line 9)\n")
        val (ok, out) = captured { command(home, release(home)).upgrade(listOf("--now")) }
        assertFalse(ok, out)
        assertTrue(out.contains("heads.one.provider (line 9)"), out)
        assertTrue(out.contains("in a terminal"), "off a terminal it says where the fix session runs: $out")
        assertTrue(calls.none { "--fix" in it }, "no fix session runs with nobody to answer it")
        assertTrue(out.contains("nothing activated"), out)
        assertFalse(Files.exists(home.resolve("share/releases/current")), "nothing became the live release")
        assertEquals(0 to 0, unitRestarts to verbRestarts, "the running daemon is not restarted")
    }

    /** upgrade-compat: a person at a terminal is not left at a refusal: the candidate's own fix session runs there,
     *  and the upgrade goes on once the candidate's check accepts the file. */
    @Test
    fun `at a terminal, a candidate that refuses the config runs its fix session and upgrades once it accepts`(
        @TempDir home: Path,
    ) {
        flatInstall(home)
        pristine(home)
        configCheck = UpgradeExit(3, "splice: splice.toml has 1 finding: heads.one.provider (line 9)\n")
        fixLeaves = UpgradeExit(0, "")
        atTerminal = true
        val (ok, out) = captured { command(home, release(home)).upgrade(listOf("--now")) }
        assertTrue(ok, out)
        assertTrue(out.contains("heads.one.provider (line 9)"), "the findings are shown first: $out")
        assertTrue(calls.any { it.takeLast(2) == listOf("check-config", "--fix") }, "the fix session ran: $calls")
        assertTrue(out.contains("accepts splice.toml now"), out)
        assertEquals("9.9.9", link(home, "current"), "the candidate became the live release")
    }

    /** A fix session that leaves a finding is the same refusal as before: nothing activated, nothing restarted. */
    @Test
    fun `at a terminal, a fix session that leaves a finding activates nothing`(@TempDir home: Path) {
        flatInstall(home)
        pristine(home)
        configCheck = UpgradeExit(3, "splice: splice.toml has 1 finding: heads.one.provider (line 9)\n")
        atTerminal = true
        val (ok, out) = captured { command(home, release(home)).upgrade(listOf("--now")) }
        assertFalse(ok, out)
        assertTrue(out.contains("nothing activated"), out)
        assertFalse(Files.exists(home.resolve("share/releases/current")), "nothing became the live release")
        assertEquals(0 to 0, unitRestarts to verbRestarts, "the running daemon is not restarted")
    }

    /** Only a clean answer permits the swap: a candidate whose check cannot answer (an older jar's unknown verb exits 2,
     *  a crash, a missing java) is no verdict, and no verdict keeps the serving daemon like a refusal does. */
    @Test
    fun `a candidate whose config check cannot answer is not activated and nothing is restarted`(@TempDir home: Path) {
        flatInstall(home)
        pristine(home)
        configCheck = UpgradeExit(2, "usage: splice <command>\n")
        val (ok, out) = captured { command(home, release(home)).upgrade(listOf("--now")) }
        assertFalse(ok, out)
        assertTrue(out.contains("could not check your splice.toml") && out.contains("exit 2"), out)
        assertFalse(Files.exists(home.resolve("share/releases/current")), "nothing became the live release")
        assertEquals(0 to 0, unitRestarts to verbRestarts, "the running daemon is not restarted")
    }

    /** The config can change after a release last booted on it, and the previous release reads it with its own
     *  findings: a rollback asks it first, and a refusal leaves the live release and the daemon exactly as they were. */
    @Test
    fun `a rollback to a release that refuses the config changes nothing and restarts nothing`(@TempDir home: Path) {
        flatInstall(home)
        pristine(home)
        val base = release(home)
        val (up, upOut) = captured { command(home, base).upgrade(listOf("--to", "v9.9.9", "--now")) }
        assertTrue(up, upOut)
        val restartsAfterUpgrade = unitRestarts to verbRestarts
        configCheck = UpgradeExit(3, "splice: splice.toml has 1 finding: heads.one.provider (line 9)\n")
        val (back, out) = captured { command(home, base).upgrade(listOf("--rollback", "--now")) }
        assertFalse(back, out)
        assertTrue(out.contains("heads.one.provider (line 9)"), out)
        assertEquals("9.9.9", link(home, "current"), "the live release did not move")
        assertEquals(INSTALLED, link(home, "previous"))
        assertEquals(restartsAfterUpgrade, unitRestarts to verbRestarts, "the running daemon is not restarted")
    }

    /** A candidate older than 0.4.0 has no `doctor --json`; its text doctor is not run against the
     *  live install for nothing, and `--to` names the tag with or without its v (review 2026-09-14). */
    @Test
    fun `a pre-0-4-0 candidate skips the JSON doctor preflight, and --to accepts a bare version`(
        @TempDir home: Path,
    ) {
        flatInstall(home)
        reportedVersion = "0.3.9"
        val (ok, out) = captured { command(home, release(home)).upgrade(listOf("--to", "0.3.9", "--now")) }
        assertTrue(ok, out)
        assertTrue(out.contains("predates doctor --json"), out)
        assertTrue(calls.none { it.contains("--json") }, "no doctor --json for a jar that ignores the flag: $calls")
        assertEquals("0.3.9", link(home, "current"))
        assertEquals(ReleaseUrls.base("v0.4.0"), ReleaseUrls.base("0.4.0"), "one tag, two spellings")
        assertEquals("https://splice.torad.ai/download/v0.4.0", ReleaseUrls.base("0.4.0"))
    }

    @Test
    fun `rollback with a version is refused instead of silently ignoring it`(@TempDir home: Path) {
        flatInstall(home)
        val (ok, out) = captured { command(home, release(home)).upgrade(listOf("--rollback", "--to", "v1.2.3")) }
        assertFalse(ok)
        assertTrue(out.contains("--rollback takes no --to"), out)
    }

    @Test
    fun `turns still in flight at the wait's limit leave the candidate staged and nothing restarted`(
        @TempDir home: Path,
    ) {
        val intact = flatInstall(home)
        inflightAfter = InflightRead.Count(2)
        maxWaitMs = 50
        val (ok, out) = captured { command(home, release(home)).upgrade(listOf("--to", "v9.9.9", "--wait")) }
        assertFalse(ok, out)
        assertTrue(out.contains("in flight"), out)
        assertFalse(Files.isSymbolicLink(home.resolve("share/splice.jar")), "nothing was activated")
        assertEquals(0, unitRestarts + verbRestarts)
        assertTrue(Files.isDirectory(home.resolve("share/releases/9.9.9")), "the candidate stays staged")
        assertIntact(intact)
    }

    @Test
    fun `default upgrade activates at once with turns in flight`(@TempDir home: Path) {
        flatInstall(home)
        inflightAfter = InflightRead.Count(3)
        val (ok, out) = captured { command(home, release(home)).upgrade(listOf("--to", "v9.9.9")) }
        assertTrue(ok, out)
        assertFalse(out.contains("in flight"), "default upgrade does not wait for turns: $out")
        assertEquals(1, unitRestarts + verbRestarts)
    }

    @Test
    fun `--now activates at once with turns in flight and never reads the count`(@TempDir home: Path) {
        flatInstall(home)
        inflightAfter = InflightRead.Count(3)
        val (ok, out) = captured { command(home, release(home)).upgrade(listOf("--to", "v9.9.9", "--now")) }
        assertTrue(ok, out)
        assertFalse(out.contains("in flight"), "no wait was printed: $out")
        assertTrue(out.contains("--now is no longer needed"), out)
        assertEquals(1, unitRestarts + verbRestarts, "the daemon restarted under the turns")
    }

    @Test
    fun `an in-flight count that cannot be read never activates`(@TempDir home: Path) {
        val intact = flatInstall(home)
        inflightAnswers = ArrayDeque(listOf(InflightRead.Count(2)))
        inflightAfter = InflightRead.Unknown("timeout")
        maxWaitMs = 50
        val cmd = command(home, release(home))
        val (ok, out) = captured { cmd.upgrade(listOf("--to", "v9.9.9", "--wait")) }
        assertFalse(ok, out)
        assertTrue(out.contains("in-flight count unknown"), out)
        assertFalse(Files.isSymbolicLink(home.resolve("share/splice.jar")), "nothing was activated")
        assertEquals(0, unitRestarts + verbRestarts)
        assertTrue(Files.isDirectory(home.resolve("share/releases/9.9.9")), "the candidate stays staged")
        assertIntact(intact)
    }
}
