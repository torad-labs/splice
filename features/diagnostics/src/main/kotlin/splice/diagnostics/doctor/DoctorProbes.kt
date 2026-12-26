// NEW: doctor's prerequisite-binary pipeline — PATH resolution, the concurrent probe run,
// and a verdict per binary. The probe table lives in DoctorBinaryTable.kt so this file is
// not billed for a constant catalogue (concentration HIGH, 2026-08-19). Split from
// DoctorCommand.kt (which owns sections, rendering, and the verdict) so each file stays
// under the function-count ceiling; the install-integrity section that shared this file
// for the same reason now lives in DoctorInstallProbes.kt, which reaches back only for
// [safePath].
package splice.diagnostics.doctor

import splice.client.GlobalSettings
import splice.client.desktop.DesktopSettingsRead
import splice.client.desktop.SettingsRead
import splice.client.wrap.ClaudeToRun
import splice.client.wrap.WrappedHead
import splice.core.config.UserHome
import splice.core.util.Cancellables
import splice.core.util.EnvReader
import splice.core.util.HandledFailures
import splice.core.util.SafeFailureText
import splice.storage.config.RunningJar
import java.nio.file.InvalidPathException
import java.nio.file.Path
import java.nio.file.Paths
import java.util.concurrent.Callable
import java.util.concurrent.CancellationException
import java.util.concurrent.ExecutionException
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit

/** Doctor's prerequisite probes as a constructed collaborator (Kotlin style law, 2026-08-15: main
 *  sources carry no top-level functions). DoctorCommand builds one and asks it for the
 *  prerequisites section; every member keeps the old function's name. */
internal class DoctorProbes(
    /** Where this process runs from — the executable's answer, handed to the install probes. */
    runningJar: RunningJar,
    /** V4-129 (FEATURES.md 4.12): read fresh per report — wrap/unwrap can flip between two `splice
     *  doctor` runs, and a cached mode would report a stale one. */
    private val wrappedHead: WrappedHead = WrappedHead(UserHome.dir()),
) {

    private val path = DoctorPathCheck(this)
    private val install = DoctorInstallProbes(this, runningJar)

    internal fun prerequisiteChecks(envReader: EnvReader): List<DoctorCheck> {
        val java = DoctorCheck("java", CheckStatus.OK, System.getProperty("java.version") ?: "unknown")
        val tasks = binaries.map { spec -> Callable { binaryCheck(spec, envReader) } }
        return listOf(java, claudeHeadModeCheck()) + claudeFiles(envReader) + runProbes(tasks)
    }

    private fun claudeFiles(env: EnvReader): List<DoctorCheck> = buildList {
        val home = UserHome.dir(env)
        GlobalSettings(home).problem()?.let { problem ->
            add(DoctorCheck("claude settings", CheckStatus.WARN, problem, "Fix ~/.claude/settings.json"))
        }
        val state = DesktopSettingsRead(home.resolve(".claude.json")).read()
        if (state is SettingsRead.Unreadable) {
            add(DoctorCheck("claude state", CheckStatus.WARN, state.why, "Fix ~/.claude.json"))
        }
    }

    /** V4-129: whether the `claude` a shell runs is wrapped by splice's launcher right now, so
     *  `splice doctor` answers "why does `claude` behave like this" without a separate command.
     *  Nov 30, 2026: said as what `claude` is, where it was the name of a Claude head mode.
     *  Internal (not private) so a test can pin it without paying for the real java/claude
     *  probes [prerequisiteChecks] also runs. */
    internal fun claudeHeadModeCheck(): DoctorCheck {
        val status = wrappedHead.status()
        val program = wrappedHead.claude()
        if (program is ClaudeToRun.Lost) {
            return DoctorCheck("claude on PATH", CheckStatus.WARN, program.reason, "splice claude use")
        }
        val detail = buildString {
            append(if (status.mode == MODE_WRAPPED) "wrapped by splice's launcher" else NOT_WRAPPED)
            status.resolvesTo?.let { append("; it resolves to $it") }
        }
        return DoctorCheck("claude on PATH", CheckStatus.INFO, detail)
    }

    /** The command the `claude on PATH` prerequisite reports as wrapped, or null when `claude` is separate. Read from the same
     *  [wrappedHead] status as [claudeHeadModeCheck], so the two rows cannot disagree: a link the prerequisite calls the
     *  wrapper is never an orphan (V4-445). */
    internal fun wrappedCommand(): String? = if (wrappedHead.status().mode == MODE_WRAPPED) CLAUDE_BINARY else null

    /** Claude Code's version for the report's `claude_code` block, from the claude this doctor's PATH
     *  resolves: the lookup the prerequisites row makes, so the two cannot disagree. It ran the bare
     *  name on the JVM's own PATH, and an absent binary's failure to start read "present (version
     *  probe failed: ...)" (CI run 36184525303). */
    internal fun claudeVersion(envReader: EnvReader): String =
        path.binaryOnPath(CLAUDE_BINARY, envReader)
            ?.let { install.capturedVersion(listOf(it.toString(), FLAG_VERSION)) }
            ?: CLAUDE_NOT_FOUND

    private fun binaryCheck(spec: BinarySpec, envReader: EnvReader): DoctorCheck {
        val found = Cancellables.runCatchingCancellable { path.binaryOnPath(spec.name, envReader) }
            .getOrElse { failure ->
                HandledFailures.record("doctor_probes.binary_on_path", failure)
                return DoctorCheck(spec.name, CheckStatus.WARN, "user shell PATH could not be read; not checked")
            } ?: return DoctorCheck(
            spec.name,
            CheckStatus.FAIL,
            spec.missingDetail,
            spec.fix,
        )
        return DoctorCheck(
            spec.name,
            CheckStatus.OK,
            install.capturedVersion(listOf(found.toString()) + spec.versionArgs),
        )
    }

    // A small fixed pool bounds concurrency; invokeAll's own timeout is a last-resort safety net on
    // top of each probe's internal waitFor (a probe that somehow ignores its own bound still can't
    // hang doctor forever). A future left incomplete at the bound is cancelled, never thrown past here.
    private fun runProbes(tasks: List<Callable<DoctorCheck>>): List<DoctorCheck> {
        val pool = Executors.newFixedThreadPool(minOf(tasks.size, PROBE_POOL_SIZE))
        return try {
            pool.invokeAll(tasks, OVERALL_BOUND_SECONDS, TimeUnit.SECONDS).map { future ->
                try {
                    future.get()
                } catch (e: CancellationException) {
                    DoctorCheck(
                        "probe",
                        CheckStatus.FAIL,
                        "probe did not complete in time (${SafeFailureText.render(e)})",
                        FIX_REDOCTOR,
                    )
                } catch (e: ExecutionException) {
                    DoctorCheck(
                        "probe",
                        CheckStatus.FAIL,
                        "probe crashed: ${e.cause?.let { SafeFailureText.render(it) }}",
                        FIX_REDOCTOR,
                    )
                }
            }
        } finally {
            pool.shutdownNow()
        }
    }

    // PATH can carry a malformed entry (garbage bytes under a non-UTF-8 jnu.encoding); Paths.get()
    // throws InvalidPathException (an IllegalArgumentException) on those — skip the entry, don't
    // let it collapse the whole PATH scan. `internal` because DoctorInstallProbes' pathCheck splits
    // PATH the same way and must skip the same entries — one parser, two readers.
    internal fun safePath(raw: String): Path? = try {
        Paths.get(raw)
    } catch (failure: InvalidPathException) {
        HandledFailures.record("doctor_probes.safe_path", failure)
        null
    }
}

internal const val PROBE_SECONDS = 4L
private const val PROBE_POOL_SIZE = 4

/** ClaudeHeadStatus.mode when `claude` on PATH is the launch shim. */
private const val MODE_WRAPPED = "wrapped"
private const val NOT_WRAPPED = "Claude Code's own, not wrapped"
private const val OVERALL_BOUND_SECONDS = PROBE_SECONDS * 3
private const val FIX_REDOCTOR = "re-run: splice doctor"
