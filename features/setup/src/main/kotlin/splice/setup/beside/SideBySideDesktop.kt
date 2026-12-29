// NEW: side-by-side-launchers. Prepares and launches a second, isolated Claude Desktop instance
// ("Claude (Splice)") pointed at Splice's door without touching the user's default Claude Desktop
// configuration or personal claude.ai login.
package splice.setup.beside

import splice.client.desktop.DesktopAppConfig
import splice.client.desktop.DesktopConfigId
import splice.client.desktop.DesktopProfiles
import splice.core.config.UserHome
import splice.core.terminal.TerminalOutput
import splice.core.util.Cancellables
import splice.core.util.EnvReader
import splice.core.util.HandledFailures
import splice.core.util.LogSink
import splice.core.wire.HttpStatus
import splice.daemonclient.ControlPlaneClient
import splice.daemonclient.LocalDaemon
import splice.daemonclient.PostReading
import splice.desktop.DOOR_PATH
import splice.desktop.REMOTE_DOOR_PATH
import splice.desktop.record.DesktopKey
import splice.desktop.record.DesktopRecords
import splice.desktop.seatd.SeatdAdvice
import splice.desktop.setup.AppLauncherInstall
import splice.desktop.setup.AppLauncherRefresh
import splice.desktop.setup.CLAUDE_SPLICE_DESKTOP_ENV
import splice.desktop.setup.DesktopAppLibrary
import splice.desktop.setup.DesktopLibraryFiles
import splice.desktop.setup.DesktopPolicyOverrides
import splice.desktop.setup.DesktopProfileSync
import splice.desktop.setup.DesktopPrograms
import splice.desktop.setup.LegacyBesideRepair
import splice.desktop.setup.MAC_APPS_DIR_ENV
import splice.desktop.setup.MAC_APPS_DIR_PROPERTY
import splice.desktop.setup.SIDE_BY_SIDE_CONFIG_ID
import splice.desktop.setup.SIDE_BY_SIDE_DESKTOP_FILE
import splice.desktop.setup.SIDE_BY_SIDE_DIR_NAME
import splice.desktop.setup.SIDE_BY_SIDE_WM_CLASS
import splice.desktop.setup.SideBySideLaunchers
import splice.setup.DaemonUp
import splice.storage.install.SeatdOnMachine
import splice.topology.TopologyStatePaths
import java.nio.file.Files
import java.nio.file.Path

/** Spawns the resolved Claude Desktop executable with the isolated side-by-side environment. */
internal fun interface DesktopProcessStarter {
    public fun start(command: List<String>, env: Map<String, String>): Int
}

internal class SideBySideDesktop(
    private val env: EnvReader,
    private val out: TerminalOutput,
    private val err: TerminalOutput,
    private val daemon: DaemonUp,
    private val osName: String = System.getProperty("os.name").orEmpty(),
    private val starter: DesktopProcessStarter = DesktopProcessStarter(DefaultSideBySideUi::startProcess),
    private val ui: SideBySideUi = DefaultSideBySideUi.create(env, out),
) {
    private val local = LocalDaemon(env, err)
    private val paths = TopologyStatePaths(env).current()
    private val profiles = DesktopProfiles(env, osName)
    private val mac: Boolean get() = profiles.mac

    /** The isolated config root (`~/.config/claude-splice` on Linux, `~/Library/Application Support/claude-splice` on
     *  macOS) that `DesktopAppConfig.beside()` discovers automatically. */
    public fun profileDir(): Path = profiles.base.resolve(SIDE_BY_SIDE_DIR_NAME)

    /** Prepares the side-by-side Desktop library pointing at [door] without modifying default Claude Desktop. */
    public fun prepareProfile(door: String): Path {
        val profile = profileDir()
        Files.createDirectories(profile)
        val log = LogSink { err.line(it.trimEnd()) }
        val _ = DesktopKey(paths.desktopKeyFile, log).get()
        val records = DesktopRecords(paths.desktopFile, log)
        val helper = DesktopPrograms(paths.stateDir, env).lay(door)
        val config = DesktopAppConfig(env = env, osName = osName, baseDir = profile)
        val overrides = DesktopPolicyOverrides(paths.desktopPolicyOverridesFile)
        val library = DesktopAppLibrary(
            config,
            profileSync = DesktopProfileSync(env, osName),
            overrides = overrides,
            log = log,
        )
        val files = DesktopLibraryFiles()
        val repair = LegacyBesideRepair(files)
        val applied = files.read(config.meta)?.let(config::applied)
        val alreadyOnDoor = applied != null &&
            DesktopConfigId.valid(applied) &&
            library.doorOf(applied)?.trimEnd('/') == door.trimEnd('/')
        // Under the revision already recorded, so a profile laid again while a reopen notice is pending can clear it.
        val revision = records.get().configRevision
        if (alreadyOnDoor) {
            repair.clearHybridPointer(config)
            library.publish(door, revision = revision)
        } else {
            library.putIn(SIDE_BY_SIDE_CONFIG_ID, door, helper, held = null, revision = revision)
        }
        // On only once the profile is there to run, and before a cold daemon starts and reads it.
        records.update { it.copy(on = true) }
        // Retire unread legacy `splice-side-by-side.json` only AFTER the valid UUID configuration is live.
        repair.retire(config)
        Cancellables.runCatchingBestEffort {
            when (val refresh = SideBySideLaunchers(env, osName).refreshManaged()) {
                is AppLauncherRefresh.Refreshed,
                is AppLauncherRefresh.Current,
                AppLauncherRefresh.Absent,
                -> Unit
                is AppLauncherRefresh.Fallback ->
                    out.line("splice: kept launcher at ${refresh.path} (${refresh.reason})")
                is AppLauncherRefresh.Skipped -> out.line("splice: launcher refresh skipped (${refresh.reason})")
            }
        }.onFailure { HandledFailures.record("desktop.side_by_side.refresh_launcher", it) }
        return profile
    }

    /** Checks managed policy and seatd, resolves the Desktop binary, prepares the isolated profile (enabling
     *  `desktop.json` before starting a cold daemon), ensures the daemon is ready, checks Code-tab wrapper policy,
     *  and launches Claude Desktop side-by-side. */
    public fun launch(extraArgs: List<String>): Int {
        val managedRefusal = DesktopAppLibrary(DesktopAppConfig(env = env, osName = osName))
            .takeIf(DesktopAppLibrary::managed)
            ?.refusal()
        if (managedRefusal != null) {
            err.line("splice: $managedRefusal")
            err.line(
                "splice: Claude Desktop applies managed configurations to side-by-side profiles too, so " +
                    "Claude (Splice) would ignore Splice's local config. Use `splice launch claude` instead.",
            )
            return 1
        }
        if (!ui.managedPolicy.native() && SeatdOnMachine(env).find() == null) {
            out.line("splice: ${SeatdAdvice.CODE_TAB}.")
        }
        val port = local.controlPort()
        return when (val resolved = resolveDesktopBinary()) {
            is BinaryResolution.Stop -> resolved.exitCode
            is BinaryResolution.Found -> startDesktop(resolved.path, port, extraArgs)
        }
    }

    private fun startDesktop(executable: Path, port: Int, extraArgs: List<String>): Int {
        // On another machine's door (`splice desktop on --door`), the profile names this machine's relay beside its
        // door, and a launch keeps it there (desktop-remote-door).
        val remote = DesktopRecords(paths.desktopFile) { err.line(it.trimEnd()) }.get().remoteDoor
        val door = "http://127.0.0.1:$port${if (remote != null) REMOTE_DOOR_PATH else DOOR_PATH}"
        val profile = prepareProfile(door)
        if (mac) ensureMacAppLauncher()
        val daemonOutcome = ui.ensureDaemonReady(port, daemon, out, err)
        if (daemonOutcome != null) return daemonOutcome
        publishBestEffort(port)
        ui.ensureManagedPolicy(DesktopPrograms(paths.stateDir, env).launch)
        val command = if (mac) {
            val data = DesktopProfiles(env, osName, baseDir = profile).gateway
            listOf(executable.toString(), "--user-data-dir=$data") + extraArgs
        } else {
            listOf(executable.toString(), "--class=$SIDE_BY_SIDE_WM_CLASS") + extraArgs
        }
        val extraEnv = buildMap {
            if (!mac) {
                put(SIDE_BY_SIDE_XDG_CONFIG_HOME, profile.toString())
                put("CHROME_DESKTOP", SIDE_BY_SIDE_DESKTOP_FILE)
            }
            put(CLAUDE_SPLICE_DESKTOP_ENV, "1")
        }
        val on = remote?.let { "${it.machine}'s door at ${it.url}" } ?: door
        out.line("splice: launching Claude (Splice) on $on (profile $profile)")
        return starter.start(command, extraEnv)
    }

    private fun ensureMacAppLauncher() {
        val launchers = SideBySideLaunchers(env, osName)
        Cancellables.runCatchingBestEffort {
            if (!launchers.isInstalled()) {
                val res = launchers.installDesktopApp()
                if (res is AppLauncherInstall.Skipped) out.line("splice: launcher skipped (${res.reason})")
            }
        }.onFailure { HandledFailures.record("desktop.side_by_side.install_launcher", it) }
    }

    private fun resolveDesktopBinary(): BinaryResolution {
        while (true) {
            val found = findClaudeDesktop()
            if (found != null) return BinaryResolution.Found(found)
            err.line("splice: Claude Desktop was not found on this machine")
            val stop = ui.recoverMissingBinary(out)
            if (stop != null) return BinaryResolution.Stop(stop)
        }
    }

    private fun publishBestEffort(port: Int) {
        HandledFailures.recordResult(
            Cancellables.runCatchingCancellable {
                val key = local.key()
                    ?: return@runCatchingCancellable
                val url = "http://127.0.0.1:$port/api/desktop/publish"
                // A freshly started daemon answers 503 on /api/desktop/publish until DaemonDesktop.open() finishes
                // initial provider catalog discovery; wait briefly so Claude Desktop does not boot with an empty picker.
                val deadline = System.nanoTime() + PUBLISH_READY_WAIT_NS
                var retry: Boolean
                do {
                    val reading = ControlPlaneClient.post(url, key, "{}", PUBLISH_TIMEOUT_MS)
                    val status = (reading as? PostReading.Answered)?.reply?.status
                    retry = status == HttpStatus.SERVICE_UNAVAILABLE && System.nanoTime() < deadline
                    if (retry) Thread.sleep(PUBLISH_RETRY_MS)
                } while (retry)
            },
            "desktop.side_by_side.publish",
        )
    }

    internal fun findClaudeDesktop(): Path? {
        val candidates = if (mac) {
            val appsRoot = System.getProperty(MAC_APPS_DIR_PROPERTY)?.takeIf { it.isNotBlank() }?.let(Path::of)
                ?: env(MAC_APPS_DIR_ENV)?.takeIf { it.isNotBlank() }?.let(Path::of)
                ?: Path.of("/Applications")
            listOf(
                appsRoot.resolve("Claude.app/Contents/MacOS/Claude"),
                UserHome.dir(env).resolve("Applications/Claude.app/Contents/MacOS/Claude"),
            )
        } else {
            val fromPath = env("PATH").orEmpty()
                .split(':')
                .filter { it.isNotBlank() }
                .map { Path.of(it, "claude-desktop") }
            // The root is this machine's, unless a test names another: a test of a machine without Desktop must
            // not find the Desktop installed on the machine that runs it.
            val system = env(LINUX_SYSTEM_ROOT_ENV)?.takeIf { it.isNotBlank() }?.let(Path::of) ?: Path.of("/")
            fromPath + LINUX_DESKTOP_PROGRAMS.map(system::resolve)
        }
        return candidates.firstOrNull { Files.isRegularFile(it) && Files.isExecutable(it) }
    }

    private sealed class BinaryResolution {
        data class Found(val path: Path) : BinaryResolution()

        data class Stop(val exitCode: Int) : BinaryResolution()
    }
}

private const val SIDE_BY_SIDE_XDG_CONFIG_HOME = "XDG_CONFIG_HOME"

// why: cold-start provider discovery can exceed 3 s; wait long enough so Claude Desktop gets its inferenceModels.
private const val PUBLISH_TIMEOUT_MS = 15_000

// why: keep retrying HTTP 503 NOT_OPEN during daemon cold start up to 12 s before giving up.
private const val PUBLISH_READY_WAIT_NS = 12_000_000_000L

// why: poll every 250 ms while waiting for the daemon door to open so launch stays fast without busy-spinning.
private const val PUBLISH_RETRY_MS = 250L

// Where a Linux package puts Claude Desktop's program, under the system root.
private val LINUX_DESKTOP_PROGRAMS = listOf(
    "usr/bin/claude-desktop",
    "usr/local/bin/claude-desktop",
    "opt/Claude/claude-desktop",
)

/** The folder Linux's system paths are read under, in place of `/`. */
internal const val LINUX_SYSTEM_ROOT_ENV = "SPLICE_LINUX_SYSTEM_ROOT"
