// NEW: V4-129 — the default-command shim (FEATURES.md 4.12 "Wrap"). The operator's plain `claude`
// on PATH becomes a splice launcher over the vanilla config, which this file never writes (V4-445): a
// wrapped launch runs Claude Code with no CLAUDE_CONFIG_DIR, so it reads the operator's real ~/.claude.json
// and ~/.claude exactly as a plain `claude` does, and the head's own settings ride the launch (LaunchService).
// Wrap changes one symlink, its state file and the launcher-owner locator. Three hazards this file exists to close:
//   - SELF-EXEC: app/src/main/dist/bin/splice-launch execs its recipe's argv[0] by resolving it through PATH, and
//     LaunchService plants the bare string "claude" there. The moment `claude` on PATH IS the shim,
//     every head's launch (not only the wrapped one) would resolve argv[0] back to the shim that is
//     currently running, recursing forever. WrapStateStore is the one fact LaunchService reads on
//     every launch (WrapStateRead) to plant the REAL absolute binary path instead — written BEFORE
//     the symlink swap below, so a crash between the two leaves LaunchService already answering the
//     absolute path while `claude` on PATH is still, in fact, untouched (harmless: same target,
//     spelled absolutely) rather than the reverse ordering, which would leave every head resolving
//     a shim with nothing telling them not to.
//   - THE UPDATER: `~/.local/bin/claude` is a symlink Claude Code owns, and it re-points it on every release
//     (2.1.282 to .285 in four days), which replaces the shim and pins the recorded binary to a version the
//     updater then deletes. [WrappedHead.reconcile] notices, records the live binary and puts the shim
//     back; the daemon runs it at start and on a watch of the bin directory (WrapGuard).
//   - THE DAEMON'S OWN SWAP: unwrap swaps the same symlink, and the watch would read that as an update and
//     wrap again. wrap, unwrap and reconcile therefore take one lock, and unwrap clears the state inside it.
// "no pool, no isolation, no un-link on a wrapped head" (the row title): this class does not touch
// Topology, ManagedHead or the account pool — it is a self-contained shim-and-state mechanism.
// DTOs, read seams and outcome types live in WrappedHeadTypes.kt (concentration, 2026-09-20). Same
// package, same FQCNs.
package splice.client.wrap

import splice.client.Keys
import splice.client.SymlinkOp
import splice.client.resume.LinkRepair
import splice.core.topology.CLAUDE_COMMAND
import splice.core.util.Cancellables
import splice.core.util.HandledFailures
import splice.core.util.WallClock
import splice.storage.config.InstallPaths
import splice.storage.io.PathProbe
import java.nio.file.Files
import java.nio.file.LinkOption.NOFOLLOW_LINKS
import java.nio.file.Path
import java.nio.file.Paths
import java.nio.file.StandardCopyOption.ATOMIC_MOVE
import java.nio.file.StandardCopyOption.COPY_ATTRIBUTES
import java.nio.file.StandardCopyOption.REPLACE_EXISTING
import java.util.UUID
import kotlin.io.path.isSymbolicLink

private const val SHIM_NAME = "splice-launch"

/** Puts a pre-V4-445 wrap's backed-up operator files back. */
private object WrapBackups {
    /** The end of an unwrap. A wrap made before V4-445 copied the operator's settings.json and .claude.json aside and
     *  rewrote both in [home]; its backups go back. A wrap now records none. The state goes last: while a backup cannot
     *  be put back it still names it, so the next unwrap tries again. */
    fun finish(home: Path, state: WrapState?, store: WrapStateStore) {
        if (state != null) {
            restore(home.resolve(Keys.SETTINGS_FILE_NAME), state.settingsBackupPath)
            restore(home.resolve(Keys.CLAUDE_JSON), state.claudeJsonBackupPath)
        }
        store.clear()
    }

    private fun restore(target: Path, backup: String) {
        if (backup.isBlank()) return
        val backupFrom = Paths.get(backup)
        // Only a backup known to be gone says there was no file before the wrap; one that cannot be read throws below.
        if (Files.notExists(backupFrom, NOFOLLOW_LINKS)) {
            HandledFailures.recordResult(
                Cancellables.runCatchingCancellable { Files.deleteIfExists(target) },
                "wrapped_head.restore_to_absence",
            )
            return
        }
        // Keep the backup available if the process exits before wrap-state removal; retries can then restore
        // the same original bytes instead of interpreting a consumed backup as original absence.
        val staged = target.resolveSibling(".${target.fileName}.splice-restore-${UUID.randomUUID()}")
        try {
            Files.copy(backupFrom, staged, COPY_ATTRIBUTES)
            Files.move(staged, target, ATOMIC_MOVE, REPLACE_EXISTING)
        } finally {
            HandledFailures.recordResult(
                Cancellables.runCatchingCleanup { Files.deleteIfExists(staged) },
                "wrapped_head.staged_restore_cleanup",
            )
        }
    }
}

/** The pre-flight read [WrappedHead.wrap] needs before it writes anything — split out so neither
 *  function's return count trips the wall (Kotlin style law: ReturnCount <= 3). */
internal sealed class WrapPreflight {
    data class Ready(val shadowedTarget: String, val realBinaryPath: String) : WrapPreflight()
    data class Refused(val reason: String) : WrapPreflight()
}

/** What wrapping `claude` would preserve, read from the symlink at the command path. */
internal object SymlinkPreflight {
    fun ready(cmd: Path): WrapPreflight {
        val shadowedTarget = Files.readSymbolicLink(cmd).toString()
        // The null becomes the dangling-link Refused below.
        val realBinaryPath = PathProbe.resolved(cmd)?.toString()
        return if (realBinaryPath != null) {
            WrapPreflight.Ready(shadowedTarget, realBinaryPath)
        } else {
            WrapPreflight.Refused(
                "$cmd -> $shadowedTarget does not resolve to a real file; refusing to wrap a dangling link",
            )
        }
    }
}

/** V4-129: wrap/unwrap orchestration — see file header for the two hazards this closes.
 *
 *  It is also the [WrapStateRead] every launch plants argv[0] from, so the fact wrap WRITES and the
 *  fact a launch READS come from one object and one state file. */
public class WrappedHead(
    private val home: Path,
    private val installPaths: InstallPaths = InstallPaths(),
    private val stateStore: WrapStateStore = WrapStateStore(),
    private val symlink: SymlinkOp = SymlinkOp { link, target -> Files.createSymbolicLink(link, target) },
    private val now: WallClock = WallClock(System::currentTimeMillis),
) : WrapStateRead {
    private val links = WrapLinks(symlink, now)
    private val installs = ClaudeInstalls(home, stateStore.unwrapped, shimPath)
    private val commandPath: Path get() = installPaths.binDir.resolve(CLAUDE_COMMAND)
    private val shimPath: Path get() = installPaths.shareDir.resolve(SHIM_NAME)
    private val vanillaDir: Path get() = home.resolve(Keys.VANILLA_DIR)

    public fun realBinaryPath(): String? = (claude() as? ClaudeToRun.Wrapped)?.path

    public fun found(caller: CallerPath?): List<Path> = installs.found(caller)

    public fun runnable(path: Path): Boolean = installs.valid(path)

    override fun claude(caller: CallerPath?): ClaudeToRun {
        val recorded = current()
        if (recorded != null) return ClaudeToRun.Wrapped(recorded)
        if (!links.isWrapShim(commandPath, shimPath)) return ClaudeToRun.ThroughPath
        return stateStore.locked { recover(caller) }
    }

    private fun current(): String? {
        val value = stateStore.read().state?.realBinaryPath ?: return null
        val path = PathProbe.spelled(value) ?: return null
        return value.takeIf { installs.valid(path) && WrapBinaryVersions.newerBeside(path) == null }
    }

    private fun recover(caller: CallerPath?): ClaudeToRun {
        if (!links.isWrapShim(commandPath, shimPath)) return ClaudeToRun.ThroughPath
        current()?.let { return ClaudeToRun.Wrapped(it) }
        val state = stateStore.read()
        val recorded = state.state?.realBinaryPath?.let(PathProbe::spelled)
        val beside = recorded?.let(WrapBinaryVersions::newestBeside)?.takeIf(installs::valid)
        val found = installs.found(caller)
        val target = beside ?: installs.saved() ?: found.singleOrNull()
        val problem = state.problem() ?: "the recorded program no longer works"
        return if (target == null) {
            ClaudeToRun.Lost("splice lost track of Claude Code: $problem. Choose with splice claude use <path>", found)
        } else {
            saveProgram(target)
            ClaudeToRun.Wrapped(target.toString(), "Found Claude Code at $target. Change: splice claude use <path>")
        }
    }

    public fun use(path: Path): WrapResult = stateStore.locked {
        val hasRecordedWrap = stateStore.read().state != null && Files.exists(shimPath, NOFOLLOW_LINKS)
        when {
            !installs.valid(path) -> WrapResult.Refused("$path is not a runnable Claude Code program")
            !links.isWrapShim(commandPath, shimPath) && !hasRecordedWrap ->
                WrapResult.Refused("claude already runs directly. To wrap it: splice claude door")
            else -> {
                saveProgram(path.toAbsolutePath())
                if (!links.isWrapShim(commandPath, shimPath)) {
                    Files.createDirectories(commandPath.parent)
                    links.atomicSymlink(commandPath, shimPath)
                }
                WrapResult.Ok(status())
            }
        }
    }

    private fun shadowTarget(state: WrapState?, path: Path): String =
        if (state?.shadowedSymlinkTarget?.isBlank() == true) "" else path.toString()

    private fun saveProgram(path: Path) {
        val old = stateStore.read().state
        val next = WrapState(
            path.toString(),
            shadowTarget(old, path),
            shimPath.toString(),
            old?.settingsBackupPath.orEmpty(),
            old?.claudeJsonBackupPath.orEmpty(),
            now(),
        )
        stateStore.write(next)
        stateStore.recordLauncherOwner(home, shimPath, installPaths.launcherProfile)
        links.atomicSymlink(stateStore.unwrapped, path)
    }

    /** V4-129 review: the launch a `/launch/<[command]>` makes THROUGH the wrapped default command,
     *  or null. The shim takes its head from its own basename, so a wrapped `claude` posts
     *  `/launch/claude` — a name no head carries, which 404'd every wrapped `claude` until unwrap.
     *  Non-null exactly when [command] is `claude` AND `claude` is wrapped: the state is present, or the shim
     *  stands in for it and the state cannot be used (that launch is refused where argv[0] is chosen, with the
     *  reason, rather than answered as an unknown head). The caller then launches the splice-owned Claude head over
     *  [WrappedLaunch.configDir], the vanilla ~/.claude. */
    public fun launchThrough(command: String): WrappedLaunch? =
        if (command == CLAUDE_COMMAND && wrapped()) WrappedLaunch(vanillaDir) else null

    /** The launch the Claude head makes by its own name: over the person's own ~/.claude, as a wrapped `claude`
     *  launches, whether `claude` is wrapped or not. The head has one Claude Code home, and so one login, whichever
     *  name starts it (Nov 12, 2026: claude and claude-splice were two identities, though Claude is used only
     *  via splice). Its own name once ran Claude Code over a second home, which asked for a second sign-in. */
    public fun ownHome(): WrappedLaunch = WrappedLaunch(vanillaDir)

    /** The person's `claude` command, where `splice install` links it, while it is wrapped: what a session started
     *  through it is started by again (a relaunch, Oct 26, 2026). Null while `claude` is not wrapped. */
    private fun wrapped(): Boolean = stateStore.read().state != null || links.isWrapShim(commandPath, shimPath)

    public fun command(): Path? = commandPath.takeIf { launchThrough(CLAUDE_COMMAND) != null }

    public fun status(): ClaudeHeadStatus {
        val cmd = commandPath
        val shim = shimPath
        val wrapped = links.isWrapShim(cmd, shim)
        // An unresolvable command reports no resolvesTo.
        val resolvesTo = PathProbe.resolved(cmd)?.toString()
        return ClaudeHeadStatus(
            mode = if (wrapped) "wrapped" else "separate",
            resolvesTo = resolvesTo,
            shimPath = shim.toString(),
            realBinaryPath = if (wrapped) current() else null,
        )
    }

    /** Wrap writes the state file and swaps the `claude` symlink for the shim, and nothing else: the vanilla
     *  ~/.claude.json and ~/.claude are neither copied nor rewritten (V4-445). With the [caller]'s PATH, a bin folder
     *  with no `claude` gets a link to the shim that starts the `claude` that PATH runs, and a wrap that shell would
     *  never reach is refused, with what to change; with no PATH known, a missing `claude` is refused as before. */
    public fun wrap(caller: CallerPath? = null): WrapResult = stateStore.locked {
        val cmd = commandPath
        val shim = shimPath
        if (links.isWrapShim(cmd, shim)) return@locked WrapResult.Ok(status())
        when (val preflight = links.preflight(cmd, shim, CLAUDE_COMMAND, caller)) {
            is WrapPreflight.Refused -> WrapResult.Refused(preflight.reason)
            is WrapPreflight.Ready -> performWrap(cmd, shim, preflight)
        }
    }

    /** Puts `claude` back on the real binary the updater now points it at, or the newest one when the
     *  recorded one is gone. */
    public fun unwrap(path: Path? = null): Unwrapped = stateStore.locked {
        val state = stateStore.read().state
        if (!links.isWrapShim(commandPath, shimPath)) {
            if (state != null) WrapBackups.finish(vanillaDir, state, stateStore)
            Unwrapped(status(), "claude already runs directly")
        } else {
            val target = path ?: restoreTarget(state)
            performUnwrap(commandPath, state, target)
        }
    }

    private fun restoreTarget(state: WrapState?): Path? {
        // A blank shadow means there was no command in the bin directory before wrap.
        if (state?.shadowedSymlinkTarget?.isBlank() == true) return null
        val saved = state?.let { WrapBinaryVersions.liveTarget(commandPath, it) }
        return saved?.takeIf { installs.valid(commandPath.resolveSibling(it)) } ?: found(null).firstOrNull()
    }

    /** Keeps `claude` wrapped across Claude Code's own updates (V4-445). The updater re-points
     *  `~/.local/bin/claude` at the new version and deletes old ones, which replaces the shim and pins
     *  [WrapState.realBinaryPath] to a file that is gone; or it downloads a release beside the running one
     *  and leaves `claude` alone, and then the record moves to it. When the state says wrapped and `claude` is not the
     *  shim, this records what `claude` points at now and puts the shim back, the state first (the crash
     *  ordering in the file header). Idempotent, and quiet when nothing changed, so a directory watch and a
     *  timer can both call it. It never invents a target: a `claude` that is missing, dangling or not a
     *  symlink is [ReconcileResult.Waiting], and left exactly as found. */
    public fun reconcile(): ReconcileResult = stateStore.locked {
        val stored = stateStore.read()
        when {
            links.isWrapShim(commandPath, shimPath) && current() == null -> recoverWrap()
            stored is StoredWrap.Present -> reconcileFrom(stored.state)
            stored is StoredWrap.Unreadable -> ReconcileResult.Waiting("${stored.problem()}; left as found")
            else -> ReconcileResult.NotWrapped
        }
    }

    private fun recoverWrap(): ReconcileResult = when (val chosen = recover(null)) {
        ClaudeToRun.ThroughPath -> ReconcileResult.NotWrapped
        is ClaudeToRun.Lost -> ReconcileResult.Waiting(chosen.reason)
        is ClaudeToRun.Wrapped -> ReconcileResult.Rewrapped(chosen.path)
    }

    private fun reconcileFrom(state: WrapState): ReconcileResult {
        val cmd = commandPath
        val shim = shimPath
        return when {
            !Files.exists(shim, NOFOLLOW_LINKS) -> ReconcileResult.Waiting("launch shim not found at $shim")
            links.isWrapShim(cmd, shim) -> {
                stateStore.recordLauncherOwner(home, shim, installPaths.launcherProfile)
                refreshBinary(state)
            }
            !Files.exists(cmd, NOFOLLOW_LINKS) -> ReconcileResult.Waiting("$cmd is missing")
            !cmd.isSymbolicLink() -> ReconcileResult.Waiting("$cmd is not a symlink, so it is left alone")
            else -> rewrap(cmd, shim, state)
        }
    }

    private fun performWrap(cmd: Path, shim: Path, ready: WrapPreflight.Ready): WrapResult {
        // State BEFORE the symlink swap — the safe crash ordering (file header).
        stateStore.write(
            WrapState(
                realBinaryPath = ready.realBinaryPath,
                shadowedSymlinkTarget = ready.shadowedTarget,
                shimPath = shim.toString(),
                settingsBackupPath = "",
                claudeJsonBackupPath = "",
                wrappedAtEpochMillis = now(),
            ),
        )
        stateStore.recordLauncherOwner(home, shim, installPaths.launcherProfile)
        links.atomicSymlink(stateStore.unwrapped, Paths.get(ready.realBinaryPath))
        // A Claude Code installed elsewhere leaves a home with no bin folder of its own.
        Files.createDirectories(cmd.parent)
        links.atomicSymlink(cmd, shim)
        return WrapResult.Ok(status())
    }

    private fun performUnwrap(cmd: Path, state: WrapState?, target: Path?): Unwrapped {
        if (target == null) Files.deleteIfExists(cmd) else links.atomicSymlink(cmd, target)
        WrapBackups.finish(vanillaDir, state, stateStore)
        val result = status()
        val said = result.resolvesTo?.let { "claude runs Claude Code directly again ($it)" }
            ?: "removed splice's claude link; your shell now uses PATH"
        return Unwrapped(result, said)
    }

    /** `claude` is the shim: move the record onto the newest version installed, whether the recorded one was
     *  deleted or a newer one now sits beside it. */
    private fun refreshBinary(state: WrapState): ReconcileResult {
        val recorded = Paths.get(state.realBinaryPath)
        val live = if (Files.isExecutable(recorded)) {
            WrapBinaryVersions.newerBeside(recorded) ?: recorded
        } else {
            WrapBinaryVersions.newestBeside(recorded)
                ?: return ReconcileResult.Waiting("the recorded claude $recorded is gone and none sits beside it")
        }
        // This also publishes the native target for wraps made before that link existed.
        if (!links.isWrapShim(stateStore.unwrapped, live)) links.atomicSymlink(stateStore.unwrapped, live)
        if (live == recorded) return ReconcileResult.Intact
        val shadow = shadowTarget(state, live)
        stateStore.write(state.copy(realBinaryPath = live.toString(), shadowedSymlinkTarget = shadow))
        return ReconcileResult.Rewrapped(live.toString())
    }

    /** `claude` is no longer the shim: the updater re-pointed it. Record its target as the real binary, put
     *  the shim back. */
    private fun rewrap(cmd: Path, shim: Path, state: WrapState): ReconcileResult {
        val target = Files.readSymbolicLink(cmd).toString()
        // A target that does not resolve is the Waiting below, not a failure to report.
        val real = PathProbe.resolved(cmd)
            ?: return ReconcileResult.Waiting("$cmd -> $target does not resolve yet")
        stateStore.write(
            state.copy(
                realBinaryPath = real.toString(),
                shadowedSymlinkTarget = target,
                shimPath = shim.toString(),
                wrappedAtEpochMillis = now(),
            ),
        )
        stateStore.recordLauncherOwner(home, shim, installPaths.launcherProfile)
        links.atomicSymlink(stateStore.unwrapped, real)
        links.atomicSymlink(cmd, shim)
        return ReconcileResult.Rewrapped(real.toString())
    }
}

internal class WrapLinks(private val symlink: SymlinkOp, private val now: WallClock) {
    /** What wrapping [cmd] would preserve, or why it is refused. With the [caller]'s PATH, a wrap that shell would not
     *  reach is refused too, since it would put nothing in front of the `claude` the person types. */
    fun preflight(cmd: Path, shim: Path, commandName: String, caller: CallerPath?): WrapPreflight {
        val found = when {
            !Files.exists(shim, NOFOLLOW_LINKS) ->
                WrapPreflight.Refused("launch shim not found at $shim (run: splice install)")
            !Files.exists(cmd, NOFOLLOW_LINKS) -> elsewhere(cmd, shim, commandName, caller)
            !cmd.isSymbolicLink() ->
                WrapPreflight.Refused(
                    "$cmd is not a symlink. If this is the Claude Code executable, ${LinkRepair().offer(cmd)}",
                )
            else -> SymlinkPreflight.ready(cmd)
        }
        val unreached = caller?.passesOver(cmd)
        return if (found is WrapPreflight.Ready && unreached != null) WrapPreflight.Refused(unreached) else found
    }

    /** Nothing at [cmd]: the `claude` the [caller]'s PATH runs is the one to start, recorded as PATH spells it so a
     *  package manager that re-points it is followed; the blank shadowed target says nothing was at [cmd]. */
    private fun elsewhere(cmd: Path, shim: Path, commandName: String, caller: CallerPath?): WrapPreflight {
        val found = caller?.claude()
        return when {
            caller == null -> WrapPreflight.Refused(
                "no existing '$commandName' command found at $cmd; nothing to preserve, refusing to wrap blind",
            )
            found == null -> WrapPreflight.Refused(
                "no `$commandName` is on your PATH and there is none at $cmd, so there is no Claude Code for splice " +
                    "to start; install Claude Code (https://code.claude.com/docs/en/setup), open a new shell, and " +
                    "run `splice claude door` again",
            )
            isWrapShim(found, shim) -> WrapPreflight.Refused(
                "the `$commandName` on your PATH, $found, is splice's own launcher, not Claude Code; install Claude " +
                    "Code (https://code.claude.com/docs/en/setup) and run `splice claude door` again",
            )
            else -> WrapPreflight.Ready(shadowedTarget = "", realBinaryPath = found.toAbsolutePath().toString())
        }
    }

    /** Is [cmd] currently a link to [shim]? Compared by real path so a relative or differently
     *  spelled link to the same file still reads as wrapped. Absence or an unreadable entry reads as
     *  NOT wrapped — the honest default when the fact cannot be established (only proven state is
     *  asserted, matching every other absence read in this package). */
    fun isWrapShim(cmd: Path, shim: Path): Boolean {
        // Unresolvable reads as NOT wrapped by contract (KDoc above).
        val cmdReal = PathProbe.resolved(cmd) ?: return false
        val shimReal = PathProbe.resolved(shim) ?: return false
        return cmdReal == shimReal
    }

    /** Stage + ATOMIC_MOVE (the same shape as ClaudeConfigMaterializer.replaceWithSymlink, not
     *  reusable from here — it is a private member of that class): a failure at any point before the
     *  move leaves [link] untouched, and the move itself is one atomic step with no missing-entry
     *  window either direction. */
    fun atomicSymlink(link: Path, target: Path) {
        val staged = link.resolveSibling(".${link.fileName}.splice-wrap-${now()}")
        symlink(staged, target)
        try {
            Files.move(staged, link, ATOMIC_MOVE, REPLACE_EXISTING)
        } finally {
            HandledFailures.recordResult(
                Cancellables.runCatchingCleanup { Files.deleteIfExists(staged) },
                "wrapped_head.staged_link_cleanup",
            )
        }
    }
}
