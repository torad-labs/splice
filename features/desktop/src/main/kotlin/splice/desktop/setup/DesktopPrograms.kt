// NEW: desktop-full (docs/specs/desktop-full.md, df-app-on, df-credential and df-managed-launcher). The programs
// Claude Desktop runs for splice, each an owner-only (0700) script in the state folder, named by its absolute path:
//
//   <state dir>/desktop-credential   splice's configuration's `inferenceCredentialHelper`; runs `splice desktop
//                                    credential`, which prints the desktop key
//   <state dir>/desktop-launch       what a managed processWrapper can name; runs the optional Desktop companion
//                                    or the original Claude Code, restoring the key only for this splice's door,
//                                    where it also names the Claude Code folder splice.toml states for it, and the
//                                    MCP hub's addresses for the session's servers (DesktopMcpRoute)
//   <state dir>/desktop-mcp          what `claude_desktop_config.json` names for an MCP server reached at a URL
//                                    (desktop-3p-parity); runs `splice mcp stdio <name>`, the stdio bridge to it, or
//                                    for a server the daemon answers itself the small relay beside it, since Desktop
//                                    keeps two of these running for each server
//   <state dir>/desktop-mcp-relay    that relay (Dec 21, 2026)
//   <state dir>/chatgpt-credential   what the ChatGPT app's provider entry names as its key command (ChatGPT
//                                    (Splice)); runs `splice desktop credential chatgpt`, which prints that app's key
//
// Desktop runs them with its own environment. Absolute paths follow this installation, and key bytes never enter
// the files. Each `on` and daemon restart refreshes them while Desktop is on the gateway.
package splice.desktop.setup

import splice.client.mcp.McpAccessKey
import splice.core.config.Knob
import splice.core.config.UserHome
import splice.core.util.EnvReader
import splice.core.util.HandledFailures
import splice.desktop.catalog.DesktopCodeWindows
import splice.desktop.steer.DesktopSteerMod
import splice.desktop.steer.SignedSteerPaths
import splice.launch.install.GeminiCode
import splice.sessions.peerhost.PeerMcpLaunch
import splice.storage.config.InstallPaths
import splice.storage.config.MgmtKey
import splice.storage.config.StatePaths
import splice.storage.install.SeatdOnMachine
import splice.storage.io.SecureFile
import java.io.IOException
import java.net.URI
import java.nio.file.Files
import java.nio.file.LinkOption
import java.nio.file.Path
import java.nio.file.attribute.PosixFilePermission

public class DesktopPrograms(
    private val stateDir: Path,
    private val env: EnvReader = EnvReader(System::getenv),
    private val pipe: Path? = null,
    private val launchToml: DesktopLaunchToml = DesktopLaunchToml(env),
) {
    private val paths = StatePaths(baseOverride = stateDir.toAbsolutePath(), envReader = env)
    private val installPaths = InstallPaths(envReader = env)
    private val hooks = DesktopHooks(paths)
    private val scripts = ClientScriptMod(paths)
    private val relay = paths.stateDir.resolve(MCP_FILE + "-relay")
    private val codeLaunch = paths.stateDir.resolve("desktop-code-launch")

    /** Where the credential helper is laid. */
    public val credential: Path = stateDir.resolve(CREDENTIAL_FILE).toAbsolutePath()

    /** Where the launcher is laid. */
    public val launch: Path = stateDir.resolve(LAUNCH_FILE).toAbsolutePath()

    /** Where the MCP bridge is laid: the command `claude_desktop_config.json` names for a server reached at a URL. */
    public val mcp: Path = stateDir.resolve(MCP_FILE).toAbsolutePath()

    /** Where the ChatGPT app's key command is laid. */
    public val chatgptCredential: Path = stateDir.resolve(CHATGPT_CREDENTIAL_FILE).toAbsolutePath()

    /** Both programs laid for this process's Java and jar; the credential helper's absolute path, which splice's
     *  configuration names. */
    public fun lay(door: String? = null): Path {
        val port = door?.let { URI(it).port } ?: Knob.CONTROL_PORT.count().toInt()
        val sessionHeader = hooks.lay(port)
        // Laid files stay when the switch goes off: a session that loaded them still runs, and no new one is told of them.
        val clientScripts = launchToml.clientScripts()
        if (clientScripts) scripts.lay(port)
        val xdgConfig = env("XDG_CONFIG_HOME")
            ?.trim()
            ?.takeIf(String::isNotEmpty)
            ?.let(Path::of)
            ?: UserHome.dir().resolve(".config")
        DesktopSteerMod(paths, SignedSteerPaths(paths.stateDir, xdgConfig)).lay(port)
        val merger = checkNotNull(javaClass.getResource("/desktop-code-launch.pl")).readText()
        SecureFile.writeAtomic(codeLaunch, merger, ownerOnlyExecutable)
        val machine = SeatdOnMachine(env)
        val resolvedPipe = pipe ?: machine.launcherPipe()
        val fallbackPipe = if (pipe == null) {
            installPaths.desktopPipe?.takeUnless { it == resolvedPipe }
                ?: machine.find()?.pipe?.takeUnless { it == resolvedPipe }
        } else {
            null
        }
        val binDirForSeatd = installPaths.binDir.takeIf { pipe == null }
        SecureFile.writeAtomic(
            credential,
            spliceExecScript(
                "# Laid by splice for Claude Desktop. It holds no key: it runs `splice desktop credential`,\n" +
                    "# which reads the desktop key from splice's state folder.\n",
                "desktop credential",
            ),
            ownerOnlyExecutable,
        )
        SecureFile.writeAtomic(
            launch,
            launcher(
                mapOf(
                    "desktop_key" to paths.desktopKeyFile.toString(),
                    "port" to port.toString(),
                    "pipe" to resolvedPipe?.toString().orEmpty(),
                    "fallback_pipe" to fallbackPipe?.toString().orEmpty(),
                    "seatd_bin_dir" to binDirForSeatd?.toString().orEmpty(),
                    "harness_map" to paths.desktopHarnessesFile.toString(),
                    "hooks" to hooks.file.toString(),
                    "code_launch" to codeLaunch.toString(),
                    "windows" to DesktopCodeWindows(paths.stateDir).file.toString(),
                    "peer_mcp" to PeerMcpLaunch(env).inlineConfig(),
                    "code_config_dir" to launchToml.codeConfigDir(),
                    "script_mod" to if (clientScripts) scripts.launch.folder.toString() else "",
                    "mcp_url" to "http://127.0.0.1:$port/hooks/desktop-mcp",
                    "auth_file" to sessionHeader.toString(),
                    "SPLICE_STATE_DIR" to paths.stateDir.toString(),
                ),
                launchToml.seatGroup(),
            ),
            ownerOnlyExecutable,
        )
        return credential
    }

    /** The ChatGPT app's key command laid for this process's Java and jar where it does not already read so: what the
     *  provider entry in the app's `config.toml` names (ChatGptConfigToml). It holds no key. */
    public fun layChatGptCredential(): Path {
        val text = spliceExecScript(
            "# Laid by splice for the ChatGPT app. It holds no key: it runs `splice desktop credential chatgpt`,\n" +
                "# which reads the app's key from splice's state folder.\n",
            "desktop credential chatgpt",
        )
        layExecutable(chatgptCredential, text)
        return chatgptCredential
    }

    /** Whether the laid launcher starts seats in the seatd group splice.toml names now, and in none where it names
     *  none; false where no launcher is laid. */
    public fun seatGroupLaid(): Boolean {
        if (!Files.isRegularFile(launch, LinkOption.NOFOLLOW_LINKS)) return false
        val held = Files.readAllLines(launch).filter { it.startsWith("$SEAT_GROUP_VARIABLE=") }
        return held == listOfNotNull(launchToml.seatGroup()?.let { "$SEAT_GROUP_VARIABLE=${DesktopShell.word(it)}" })
    }

    /** The MCP bridge laid for this process's Java and jar where it does not already read so; its absolute path. It
     *  asks the daemon on [port] for a server first, through the relay, and is Java only for one it does not answer. */
    public fun layMcp(port: Int): Path {
        layExecutable(relay, checkNotNull(javaClass.getResource("/desktop-mcp-relay.pl")).readText())
        val asked = DesktopShell.assignments(
            mapOf(
                "relay" to relay.toString(),
                "port" to port.toString(),
                "key_file" to accessKeyFile().toString(),
            ),
        )
        val text = spliceExecScript(
            "# Laid by splice for Claude Desktop. It holds no key: it runs `splice mcp stdio <name>`,\n" +
                "# which reads the MCP access key from splice's state folder.\n",
            "mcp stdio \"\$@\"",
            before = asked + checkNotNull(javaClass.getResource("/desktop-mcp.sh")).readText(),
            java = SMALL_JAVA,
        )
        layExecutable(mcp, text)
        return mcp
    }

    /** The MCP access key's file, with the key in it. The daemon writes a new install's at the first call that needs it,
     *  and the relay only reads it, so without one yet it would leave every server to the Java bridge. */
    private fun accessKeyFile(): Path {
        val key = McpAccessKey(paths.stateDir, paths.mgmtKeyFile, source = MgmtKey(paths)::get)
        try {
            val _ = key()
        } catch (failure: IOException) {
            // the bridge says why, at the first call Desktop makes
            HandledFailures.record("desktop_programs.publish_mcp_key", failure)
        }
        return key.publicationFile()
    }

    private fun layExecutable(file: Path, text: String) {
        val held = if (Files.isRegularFile(file, LinkOption.NOFOLLOW_LINKS)) Files.readString(file) else null
        val mode = if (held == null) null else Files.getPosixFilePermissions(file, LinkOption.NOFOLLOW_LINKS)
        if (held != text || mode != ownerOnlyExecutable) SecureFile.writeAtomic(file, text, ownerOnlyExecutable)
    }

    /** Every program taken away; whether there was one. The script mod stays: terminal sessions on the door load it too,
     *  and one that runs would lose it. */
    public fun remove(): Boolean {
        val programs = listOf(credential, launch, mcp, relay, codeLaunch, hooks.file, hooks.foreground)
        return programs.map(Files::deleteIfExists).any { it }
    }

    /** The launcher for [variables]; with a [group], each seatd-pipe exec also names it. Without one the launcher is
     *  the template as it is, byte for byte, so an install that sets no group runs exactly what it ran before. */
    private fun launcher(variables: Map<String, String>, group: String?): String {
        val code = GeminiCode(installPaths)
        val header = variables + code.variables + listOfNotNull(group?.let { SEAT_GROUP_VARIABLE to it })
        val script = DesktopShell.script(LAUNCH_TEMPLATE, "/bin/sh", header, code.route)
        if (group == null) return script
        val execs = script.split(PIPE_PROGRAM).size - 1
        check(execs == PIPE_EXECS) { "$LAUNCH_TEMPLATE has $execs seatd-pipe execs, not $PIPE_EXECS" }
        return script.replace(PIPE_PROGRAM, "$PIPE_PROGRAM--group \"\${$SEAT_GROUP_VARIABLE}\" ")
    }

    private fun spliceExecScript(
        header: String,
        args: String,
        before: String = "",
        java: List<String> = emptyList(),
    ): String {
        val self = SpliceSelf().command()
        val selfCmd = self.take(1) + java + self.drop(1)
        val splice = selfCmd.joinToString(" ", transform = DesktopShell::word)
        val selfJava = DesktopShell.word(selfCmd.first())
        val spliceBin = DesktopShell.word(installPaths.binDir.resolve("splice").toAbsolutePath().toString())
        val shareDir = DesktopShell.word(installPaths.shareDir.toAbsolutePath().toString())
        val state = DesktopShell.word(stateDir.toAbsolutePath().toString())
        return "#!/bin/sh\n" +
            header +
            "SPLICE_STATE_DIR=$state\n" +
            "export SPLICE_STATE_DIR\n" +
            before +
            "if [ -x $selfJava ]; then exec $splice $args; fi\n" +
            "if [ -x $spliceBin ]; then\n" +
            "  SPLICE_HEAD=splice SPLICE_SHARE_DIR=$shareDir exec $spliceBin $args\n" +
            "fi\n" +
            "exec $splice $args\n"
    }
}

// Read, written and run by its owner alone (0700).
internal val ownerOnlyExecutable = setOf(
    PosixFilePermission.OWNER_READ,
    PosixFilePermission.OWNER_WRITE,
    PosixFilePermission.OWNER_EXECUTE,
)

// The programs' names in the state folder.
internal const val CREDENTIAL_FILE: String = "desktop-credential"
private const val LAUNCH_FILE = "desktop-launch"
private const val CHATGPT_CREDENTIAL_FILE = "chatgpt-credential"
private const val MCP_FILE = "desktop-mcp"

// why: the bridge moves lines between two pipes and one socket. Java's defaults size it for this machine's memory,
// about 180 MB a process, and Desktop runs two for each server.
private val SMALL_JAVA = listOf("-Xms16m", "-XX:+UseSerialGC", "-XX:TieredStopAtLevel=1")

// The launcher's template, and how its seatd-pipe execs start: each names the program, then splice's own options.
private const val LAUNCH_TEMPLATE = "desktop-launch.sh"
private const val PIPE_PROGRAM = "--program desktop "
private const val PIPE_EXECS = 2

// The launcher's variable for splice.toml's `[desktop] seat_group`, written only where it names a group.
private const val SEAT_GROUP_VARIABLE = "seat_group"
