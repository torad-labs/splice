// NEW: side-by-side-launchers. Prepares and launches a second, isolated Claude Desktop instance
// ("Claude (Splice)") pointed at Splice's door without touching the user's default Claude Desktop
// configuration or personal claude.ai login.
package splice.app.desktop.setup

import splice.app.LifecycleWiring
import splice.app.cli.AdminSupport
import splice.app.cli.desktop.DaemonUp
import splice.app.desktop.DOOR_PATH
import splice.app.desktop.record.DesktopKey
import splice.app.desktop.record.DesktopRecords
import splice.client.desktop.DesktopAppConfig
import splice.core.config.StatePaths
import splice.core.config.UserHome
import splice.core.terminal.TerminalOutput
import splice.core.util.Cancellables
import splice.core.util.EnvReader
import splice.core.util.HandledFailures
import splice.core.util.LogSink
import splice.daemonclient.ControlPlaneClient
import splice.daemonclient.MgmtKeyRead
import java.nio.file.Files
import java.nio.file.Path

/** Spawns the resolved Claude Desktop executable with the isolated side-by-side environment. */
internal fun interface DesktopProcessStarter {
    fun start(command: List<String>, env: Map<String, String>): Int
}

internal class SideBySideDesktop(
    private val env: EnvReader = EnvReader(System::getenv),
    private val out: TerminalOutput,
    private val err: TerminalOutput,
    private val daemon: DaemonUp = DaemonUp(LifecycleWiring::ensureDaemon),
    private val osName: String = System.getProperty("os.name").orEmpty(),
    private val starter: DesktopProcessStarter = DesktopProcessStarter(DefaultSideBySideUi::startProcess),
    private val ui: SideBySideUi = DefaultSideBySideUi.create(env, out),
) {
    private val paths = StatePaths(envReader = env)
    private val mac: Boolean get() = osName.startsWith("Mac", ignoreCase = true)

    /** The isolated config root (`~/.config/claude-splice` on Linux, `~/Library/Application Support/claude-splice` on
     *  macOS) that `DesktopAppConfig.beside()` discovers automatically. */
    fun profileDir(): Path {
        val base = if (mac) {
            UserHome.dir(env).resolve("Library/Application Support")
        } else {
            env(SIDE_BY_SIDE_XDG_CONFIG_HOME)?.takeIf { it.isNotBlank() }?.let(Path::of)
                ?: UserHome.dir(env).resolve(".config")
        }
        return base.resolve(SIDE_BY_SIDE_DIR_NAME)
    }

    /** Prepares the side-by-side Desktop library pointing at [door] without modifying default Claude Desktop. */
    fun prepareProfile(door: String): Path {
        val profile = profileDir()
        Files.createDirectories(profile)
        val log = LogSink { err.line(it.trimEnd()) }
        val _ = DesktopKey(paths.desktopKeyFile, log).get()
        val records = DesktopRecords(paths.desktopFile, log)
        records.update { it.copy(on = true) }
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
        retireNamed(config, files)
        val applied = files.read(config.meta)?.let(config::applied)
        val alreadyOnDoor = applied?.let(library::doorOf)?.trimEnd('/') == door.trimEnd('/')
        if (alreadyOnDoor) {
            library.publish(door)
        } else {
            library.putIn(SIDE_BY_SIDE_CONFIG_ID, door, helper, held = null)
        }
        return profile
    }

    /** The configuration splice 0.7.0 wrote into this profile under [NAMED_CONFIG_ID], taken out. Desktop never read
     *  it (DesktopAppConfig.withSplice), so a profile that applies it opens on the claude.ai sign-in; with it gone the
     *  profile applies nothing and the configuration written next takes its place. */
    private fun retireNamed(config: DesktopAppConfig, files: DesktopLibraryFiles) {
        Files.deleteIfExists(config.file(NAMED_CONFIG_ID))
        val meta = files.read(config.meta) ?: return
        val without = config.withoutSplice(meta, NAMED_CONFIG_ID, previous = null)
        if (without != meta) files.write(config.meta, without)
    }

    /** Checks seatd, resolves the Desktop binary, prepares the isolated profile (enabling `desktop.json` before
     *  starting a cold daemon), ensures the daemon is ready, checks managed policy, and launches Claude Desktop
     *  side-by-side. */
    fun launch(extraArgs: List<String>): Int {
        if (!ui.ensureSeatdBeforeLaunch(env, out)) return 0
        val port = AdminSupport.controlPort(env)
        return when (val resolved = resolveDesktopBinary()) {
            is BinaryResolution.Stop -> resolved.exitCode
            is BinaryResolution.Found -> startDesktop(resolved.path, port, extraArgs)
        }
    }

    private fun startDesktop(executable: Path, port: Int, extraArgs: List<String>): Int {
        val door = "http://127.0.0.1:$port$DOOR_PATH"
        val profile = prepareProfile(door)
        val daemonOutcome = ui.ensureDaemonReady(port, daemon, out, err)
        if (daemonOutcome != null) return daemonOutcome
        publishBestEffort(port)
        ui.ensureManagedPolicy(DesktopPrograms(paths.stateDir, env).launch)
        val command = if (mac) {
            listOf(executable.toString(), "--user-data-dir=${profile.resolve("Claude-3p")}") + extraArgs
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
        out.line("splice: launching Claude (Splice) on $door (profile $profile)")
        return starter.start(command, extraEnv)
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
                val key = (AdminSupport.readMgmtKey(env) as? MgmtKeyRead.Present)?.key
                    ?: return@runCatchingCancellable
                ControlPlaneClient.post("http://127.0.0.1:$port/api/desktop/publish", key, "{}", PUBLISH_TIMEOUT_MS)
            },
            "desktop.side_by_side.publish",
        )
    }

    internal fun findClaudeDesktop(): Path? {
        val candidates = if (mac) {
            listOf(
                Path.of("/Applications/Claude.app/Contents/MacOS/Claude"),
                UserHome.dir(env).resolve("Applications/Claude.app/Contents/MacOS/Claude"),
            )
        } else {
            val fromPath = env("PATH").orEmpty()
                .split(':')
                .filter { it.isNotBlank() }
                .map { Path.of(it, "claude-desktop") }
            fromPath + listOf(
                Path.of("/usr/bin/claude-desktop"),
                Path.of("/usr/local/bin/claude-desktop"),
                Path.of("/opt/Claude/claude-desktop"),
            )
        }
        return candidates.firstOrNull { Files.isRegularFile(it) && Files.isExecutable(it) }
    }

    private sealed class BinaryResolution {
        data class Found(val path: Path) : BinaryResolution()

        data class Stop(val exitCode: Int) : BinaryResolution()
    }
}

internal const val SIDE_BY_SIDE_DIR_NAME: String = "claude-splice"
internal const val SIDE_BY_SIDE_WM_CLASS: String = "ai.torad.claude-splice"
internal const val SIDE_BY_SIDE_DESKTOP_FILE: String = "ai.torad.claude-splice.desktop"
internal const val SIDE_BY_SIDE_APP_NAME: String = "Claude (Splice)"
internal const val CLAUDE_SPLICE_DESKTOP_ENV: String = "CLAUDE_SPLICE_DESKTOP"

// The side-by-side configuration's id: one fixed id per profile, in the shape Desktop reads (DesktopAppConfig.withSplice).
internal const val SIDE_BY_SIDE_CONFIG_ID: String = "7148b1a4-cf16-4acb-8147-275ca39063b2"

// The id splice 0.7.0 gave it, which Desktop does not read.
private const val NAMED_CONFIG_ID = "splice-side-by-side"
private const val SIDE_BY_SIDE_XDG_CONFIG_HOME = "XDG_CONFIG_HOME"

// why: best-effort first-launch publish must not stall launching Claude Desktop if the daemon is busy or older
private const val PUBLISH_TIMEOUT_MS = 3_000
