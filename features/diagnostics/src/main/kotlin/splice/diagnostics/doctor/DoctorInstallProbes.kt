// NEW: doctor's install-integrity section — jar, launch shim, per-command wrappers, and whether the
// bin dir is on PATH. Split from DoctorProbes.kt, which is the prerequisite-binary pipeline: the two
// sections share no state and no control flow, only the one-line PATH parser, so they were
// co-located for the function-count ceiling rather than because they belong together. Its semantic
// owner is InstallCommand (which writes every artifact checked here), and that class is itself at
// the 14-function ceiling — hence a collaborator of its own.
package splice.diagnostics.doctor

import splice.core.config.InstallPaths
import splice.core.config.RunningJar
import splice.core.retired.CommandRetirements
import splice.core.topology.CLAUDE_SPLICE_COMMAND
import splice.core.topology.Topology
import splice.core.util.Cancellables
import splice.core.util.EnvReader
import splice.core.util.HandledFailures
import splice.core.util.SafeFailureText
import splice.launch.install.InstallShim
import splice.topology.TopologyLoader
import splice.topology.TopologyStatePaths
import java.nio.file.Files
import java.nio.file.Path
import java.util.concurrent.TimeUnit

internal const val FIX_RELINK = "splice install --all"

// The only writers of the launch shim: install.sh copies it from a checkout or a release, and nothing
// in the jar carries its bytes. `splice install --all` only LINKS wrappers onto the shim already
// there, so naming it as the remedy for a stale shim sent the operator to a command that leaves the
// shim exactly as stale (V4-220 item 4).
private const val FIX_REINSTALL_SHIM = "reinstall splice's launcher"
private const val REINSTALL_SHIM_DETAIL = "Run ./install.sh from a checkout, or re-run the release installer."

/** Doctor's install-integrity probes as a constructed collaborator (Kotlin style law, 2026-08-15:
 *  main sources carry no top-level functions). [probes] is injected for one thing only: the
 *  malformed-PATH-entry parser this section shares with the prerequisite pipeline, which stays with
 *  the pipeline. [runningJar] is the executable's answer to where it runs from. Every member keeps
 *  the old function's name. */
internal class DoctorInstallProbes(private val probes: DoctorProbes, private val runningJar: RunningJar) {

    // The installed-shim marker is the install feature's fact (it writes the shim), so shimCheck asks
    // InstallShim rather than re-reading the file itself.
    private val installShim = InstallShim()
    private val path = DoctorPathCheck(probes)

    internal fun installationChecks(topo: DoctorTopology, envReader: EnvReader): List<DoctorCheck> {
        val paths = InstallPaths(envReader = envReader)
        val topology = (topo as? DoctorTopology.Parsed)?.topology
        val heads = topology?.heads?.map { (k, h) -> k to (h.claude.command ?: k) }.orEmpty()
        // A retired command (`splice claude retire`, or a plan `splice setup` connected) has no link on purpose: its
        // head keeps serving `claude` through the gateway, so the missing link is the state the person chose.
        val retired = topology?.let { retirements(it, envReader) }.orEmpty()
        val (gone, linked) = heads.partition { (key, _) -> key in retired }
        val commands = linked.map { it.second } + "splice"
        val shim = paths.shareDir.resolve("splice-launch")
        // Orphans are judged only against a PARSED topology: with none, every head's wrapper would
        // read as a command no head claims.
        // The wrapped `claude` is the wrapper the claude-head prerequisite reports, so it is claimed too (V4-445).
        // `claude-splice` is the side-by-side launcher `splice setup` links onto the shim; no head names it.
        val claimed = heads.map { it.second }.toSet() + commands + CLAUDE_SPLICE_COMMAND +
            listOfNotNull(probes.wrappedCommand())
        val orphans = if (topology == null) emptyList() else path.orphanWrappers(paths.binDir, shim, claimed)
        return listOf(jarCheck(), shimCheck(shim, envReader)) +
            commands.map { path.wrapperCheck(paths.binDir.resolve(it), it) } +
            gone.map { (key, command) -> retiredCheck(command, retired.getValue(key)) } +
            orphans +
            path.check(paths.binDir, envReader)
    }

    /** Each retired head's key, with the selector its models run as in `claude` (null when it pins none). */
    private fun retirements(topology: Topology, env: EnvReader): Map<String, String?> =
        CommandRetirements(TopologyStatePaths(env).of(topology).stateDir).all().associate { it.key to it.selector }

    private fun retiredCheck(command: String, selector: String?): DoctorCheck = DoctorCheck(
        WRAPPER_CHECK,
        CheckStatus.INFO,
        "'$command' is retired: its models run in `claude` (${selector?.let { "/model $it" } ?: "/model"})",
        notes = DoctorCheckNotes(command = command),
    )

    private fun jarCheck(): DoctorCheck {
        val version = TopologyLoader.gatewayVersion()
        val jar = runningJar.path()
            ?: return DoctorCheck("jar", CheckStatus.INFO, "running from classes (dev build), $version")
        // DR-86: this row is a REPORTER. DR-70's "return the path and let the consumer fail with
        // the real error" is right for the spawn consumer — but rendering OK for a jar this
        // command cannot even stat inverts doctor's own present-behind-denied-access contract.
        val failure = Cancellables.runCatchingCancellable { Files.getLastModifiedTime(jar) }.exceptionOrNull()
        return if (failure == null) {
            DoctorCheck("jar", CheckStatus.OK, "$version ($jar)")
        } else {
            DoctorCheck(
                "jar",
                CheckStatus.FAIL,
                "jar at $jar is unreadable (${SafeFailureText.render(failure)}), not missing",
                "fix access to $jar and its parents, then re-run doctor",
            )
        }
    }

    private fun shimCheck(shim: Path, envReader: EnvReader): DoctorCheck {
        // DR-69: only proven absence is "missing"; a present shim behind denied access is a
        // different (and fixable-without-reinstall) diagnosis. installedShimVersion now throws
        // on indeterminate access, classified here instead of surfacing as check-crashed.
        val statFailure = Cancellables.runCatchingCancellable { Files.getLastModifiedTime(shim) }.exceptionOrNull()
        if (statFailure != null) return shimStatFailureCheck(shim, statFailure)
        return shimVersionCheck(shim, envReader)
    }

    /** DR-69/DR-85: the three stat-failure states, each naming its own remedy — missing
     *  (install.sh), DANGLING (install.sh again: its target is gone, and the access wording
     *  would forbid exactly that), unreadable (fix access, not reinstall). */
    private fun shimStatFailureCheck(shim: Path, failure: Throwable): DoctorCheck {
        val noSuch = failure is java.nio.file.NoSuchFileException
        val entryPresent = Files.exists(shim, java.nio.file.LinkOption.NOFOLLOW_LINKS)
        return when {
            noSuch && !entryPresent -> DoctorCheck(
                "shim",
                CheckStatus.FAIL,
                "splice's launcher is missing. Expected at $shim; every head command needs it. $REINSTALL_SHIM_DETAIL",
                FIX_REINSTALL_SHIM,
            )
            noSuch -> DoctorCheck(
                "shim",
                CheckStatus.FAIL,
                "launch shim at $shim is a dangling symlink: its target is gone",
                "re-run install.sh; fixing access cannot help a link with no target",
            )
            else -> DoctorCheck(
                "shim",
                CheckStatus.FAIL,
                "launch shim at $shim is unreadable (${SafeFailureText.render(failure)}), not missing",
                "fix access to $shim and its parents, then re-run doctor",
            )
        }
    }

    private fun shimVersionCheck(shim: Path, envReader: EnvReader): DoctorCheck {
        val expected = TopologyLoader.shimVersion()
        val installed = Cancellables.runCatchingCancellable { installShim.installedShimVersion(envReader) }
            .getOrElse { failure ->
                return DoctorCheck(
                    "shim",
                    CheckStatus.FAIL,
                    "launch shim at $shim is unreadable (${SafeFailureText.render(failure)}), not missing",
                    "fix access to $shim and its parents, then re-run doctor",
                )
            }
        return if (installed == expected) {
            DoctorCheck("shim", CheckStatus.OK, "current ($expected)")
        } else {
            DoctorCheck(
                "shim",
                CheckStatus.WARN,
                "stale (installed=${installed ?: "<unmarked>"}, expected=$expected). $REINSTALL_SHIM_DETAIL",
                FIX_REINSTALL_SHIM,
            )
        }
    }

    // gh matters only when installing or upgrading from a GitHub Release: a signed-in gh verifies the
    // build provenance attestation, and without one the install proceeds on the sha256 match alone
    // (V4-217). So neither a missing nor a signed-out gh is a problem; each is the one fact that
    // says whether the next release install checks provenance.
    internal fun ghCheck(envReader: EnvReader): DoctorCheck =
        Cancellables.runCatchingCancellable { path.binaryOnPath("gh", envReader) }.fold(
            onSuccess = ::ghPathCheck,
            onFailure = { failure ->
                HandledFailures.record("doctor_install_probes.gh_path", failure)
                DoctorCheck("gh", CheckStatus.WARN, "user shell PATH could not be read; not checked")
            },
        )

    private fun ghPathCheck(found: Path?): DoctorCheck {
        val gh = found ?: return DoctorCheck(
            "gh",
            CheckStatus.INFO,
            "not installed (only needed to verify release-mode installs)",
        )
        val probe = Cancellables.runCatchingCancellable {
            val process = ProcessBuilder(gh.toString(), "auth", "status")
                .redirectOutput(ProcessBuilder.Redirect.DISCARD)
                .redirectError(ProcessBuilder.Redirect.DISCARD)
                .start()
            if (process.waitFor(PROBE_SECONDS, TimeUnit.SECONDS)) {
                process.exitValue() == 0
            } else {
                process.destroyForcibly()
                false
            }
        }
        probe.exceptionOrNull()?.let { failure ->
            // A probe that could not RUN is a different fact from an unauthenticated gh, and telling
            // the operator to `gh auth login` over a spawn failure is the misdiagnosis this wall exists
            // for. The fix stays the same; the detail says what actually happened.
            return DoctorCheck(
                "gh",
                CheckStatus.WARN,
                "installed, but `gh auth status` could not be run (${SafeFailureText.render(failure)})",
                "gh auth login",
            )
        }
        return if (probe.getOrThrow()) {
            DoctorCheck("gh", CheckStatus.OK, "${capturedVersion(listOf(gh.toString(), FLAG_VERSION))}, authenticated")
        } else {
            DoctorCheck(
                "gh",
                CheckStatus.INFO,
                "installed, not signed in; release installs and upgrades skip the provenance check",
                "gh auth login",
            )
        }
    }

    // waitFor() runs BEFORE any read: a probed binary that blocks on its inherited stdin (or just
    // hangs) must not deadlock doctor waiting on output that will never come. Only after a clean or
    // forced exit do we read — the output is tiny --version text, far below the pipe buffer, so a
    // post-exit read cannot deadlock.
    internal fun capturedVersion(command: List<String>): String = Cancellables.runCatchingCancellable {
        val process = ProcessBuilder(command).redirectErrorStream(true).start()
        if (!process.waitFor(PROBE_SECONDS, TimeUnit.SECONDS)) {
            process.destroyForcibly()
            "probe timed out"
        } else {
            val line = process.inputStream.bufferedReader().use { it.readLine() ?: "" }
            // First line only, capped — `curl --version` alone would flood the row with its feature list.
            line.trim().let { if (it.length > VERSION_MAX_CHARS) it.take(VERSION_MAX_CHARS) + "…" else it }
                .ifEmpty { "present" }
        }
    }.getOrElse { "present (version probe failed: ${SafeFailureText.render(it)})" }
}

private const val VERSION_MAX_CHARS = 48

// The row a command's link is reported under, as DoctorPathCheck names it.
private const val WRAPPER_CHECK = "wrapper"
