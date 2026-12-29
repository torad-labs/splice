// NEW: v0.4.0 FEATURES.md §5 — the launch shim is the one artifact an operator may have edited
// after install (a host that patches the launcher rewrites it in place), and it is version-locked to
// the jar: app/src/main/dist/bin/splice-launch shuts a daemon down and refuses to launch when the daemon's version is
// not its own SPLICE_GATEWAY_VERSION. So an upgrade ALWAYS activates the new release's shim; a kept
// old shim cannot launch anything (review 2026-09-14: every flat 0.3.x install kept its shim and lost
// every launch). A live shim that differs from its release's pristine copy — or has no pristine copy
// to compare with — is SAVED beside the release it belonged to (splice-launch.edited) and the diff
// against the new release's copy is printed so the operator can port the edit. Never lost.
package splice.lifecycle.upgrade

import splice.core.terminal.GREEN
import splice.core.terminal.RESET
import splice.core.terminal.TerminalOutput
import splice.core.terminal.YELLOW
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.StandardCopyOption

internal class UpgradeWrapper(private val output: TerminalOutput, private val process: UpgradeProcess) {

    /** Activates [release] at [live], whose bytes [keep] put in [previous]. */
    fun activate(live: Path, pristine: Path?, release: Path, previous: Path?) {
        LiveFile().replace(release, live)
        report(live, release, pristine, previous)
        keptEdit(live, release)
    }

    /** The release coming back kept an edit of its shim when it was left (on a host that patches the launcher,
     *  that patch): its pristine copy now runs, so the edit is named for the operator to put back. */
    private fun keptEdit(live: Path, release: Path) {
        val edited = release.resolveSibling(EDITED_SHIM)
        if (!Files.exists(edited)) return
        val label = "wrapper".padEnd(UPGRADE_PAD)
        output.line("  $YELLOW!$RESET $label this release's shim was edited when it was left;")
        val indent = "".padEnd(UPGRADE_PAD)
        output.line("  $indent   that edit is not active, and is kept at $edited (copy it over $live to restore it)")
    }

    /** Returns the file holding the bytes [live] has now — [pristine] when they are identical, [keepEditAt] (written
     *  here) when they differ or no pristine copy exists — so a failed activation can put them back; null when there
     *  is no live shim. Taken before [activate], so the caller holds it whatever fails after. */
    fun keep(live: Path, pristine: Path?, keepEditAt: Path): Path? {
        if (!Files.exists(live)) return null
        val untouched = pristine != null && Files.exists(pristine) &&
            Files.readAllBytes(live).contentEquals(Files.readAllBytes(pristine))
        if (untouched) return pristine
        Files.copy(live, keepEditAt, StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.COPY_ATTRIBUTES)
        return keepEditAt
    }

    private fun report(live: Path, release: Path, pristine: Path?, previous: Path?) {
        val label = "wrapper".padEnd(UPGRADE_PAD)
        if (previous == null || previous == pristine) {
            output.line("  $GREEN✓$RESET $label $live refreshed from the release")
            return
        }
        val comparable = pristine != null && Files.exists(pristine)
        val why = if (comparable) "edited since its release was installed" else "no pristine copy to compare with"
        output.line("  $YELLOW!$RESET $label $live refreshed from the release ($why)")
        val indent = "".padEnd(UPGRADE_PAD)
        output.line("  $indent   your copy is saved at $previous; its diff against the new release's copy:")
        output.line(diff(release, previous))
    }

    private fun diff(release: Path, live: Path): String {
        val out = process(listOf("diff", "-u", release.toString(), live.toString()), false).stdout
        val text = out.ifBlank { "(diff unavailable: release ${lines(release)} lines, live ${lines(live)} lines)" }
        return text.trimEnd().prependIndent("    ")
    }

    // An edited launcher can hold any bytes, so its lines are counted without judging its encoding.
    private fun lines(file: Path): Int = String(Files.readAllBytes(file)).trimEnd().lines().size
}
