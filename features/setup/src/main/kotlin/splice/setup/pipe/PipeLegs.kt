// NEW: desktop-antigravity (docs/specs/desktop-antigravity.md, decisions 3 and 5). Starts the program a Code tab
// session runs on for a command line: Claude Code as Desktop named it, or, for an Antigravity model, seatd's native
// `--agy` translator. Each is started with the session's environment ([LegEnvironment]), its standard input a pipe
// and its output Desktop's own.
package splice.setup.pipe

import splice.core.mcp.McpHarness
import splice.core.util.EnvReader
import splice.core.util.LogSink
import splice.desktop.acp.PeerTransfer
import splice.desktop.pipe.ClaudeLine
import splice.desktop.pipe.PipeLeg
import splice.sessions.peerhost.PeerMcpLaunch
import splice.setup.acp.DesktopPeerIdentity
import splice.storage.process.ProcessRunner
import java.nio.file.Path

/** Sets up the environment a session's program starts with: the side-by-side variables taken out, and for Claude Code
 *  ([claudeCode]) the desktop key put in where the launch is on splice's door. The translator is given no key. */
internal fun interface LegEnvironment {
    fun apply(environment: MutableMap<String, String>, claudeCode: Boolean)
}

internal fun interface GeminiTranslator {
    operator fun invoke(): Path?
}

/** Resolve the next program before stopping the current one. */
internal fun interface PreparedLeg {
    fun start(): PipeLeg
}

/** Starts programs: [gemini] resolves seatd-pipe only on a Gemini leg, [environment] sets up each one's, and
 *  [sessions] is where Claude Code keeps the records of running sessions. */
internal class PipeLegs(
    private val gemini: GeminiTranslator,
    private val environment: LegEnvironment,
    private val sessions: Path,
    private val peers: NativePeerLeg? = null,
) {
    /** No leg when the Gemini companion is missing and installation was declined or failed. */
    fun prepare(line: ClaudeLine): PreparedLeg? {
        val native = peers.takeUnless { line.antigravity }
        val command = if (line.antigravity) {
            val pipe = gemini() ?: return null
            listOf(pipe.toString(), "--agy") + line.standInArgs()
        } else {
            val original = line.words + line.args
            native?.args(original) ?: original
        }
        val builder = ProcessRunner().interactive(command).redirectInput(ProcessBuilder.Redirect.PIPE)
        environment.apply(builder.environment(), claudeCode = !line.antigravity)
        val transfer = PeerTransfer(sessions)
        transfer.configure(builder.environment(), line.antigravity)
        return PreparedLeg {
            val child = builder.start()
            native?.registered(child)
            PipeLeg(child, sessions, transfer)
        }
    }
}

/** The managed wrapper owns its native child's PID, including each new leg after a model switch. */
internal class NativePeerLeg(env: EnvReader, log: LogSink) {
    private val identity = DesktopPeerIdentity(env, log, harness = McpHarness.CLAUDE.definition.wire)
    private val mcp = PeerMcpLaunch(env)

    fun args(argv: List<String>): List<String> = mcp.claudeArgs(argv)

    fun registered(child: Process) {
        identity.childEnv(emptyList(), Path.of("").toAbsolutePath(), child.pid())
    }
}
