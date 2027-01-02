// NEW: compose `splice doctor` with the terminal and the two facts only the executable holds
// (LAYOUT-01). The doctor moved to features/diagnostics; where the running jar is comes from
// LifecycleWiring, and how a turn reaches a local runtime comes from the provider wiring's headers and
// bearer (LocalProbeInputs), the same transport the boot refusal probes with.
package splice.app

import splice.client.wrap.WrapProfile
import splice.codemode.nativehost.NativeHostArtifact
import splice.core.terminal.TerminalOutput
import splice.core.util.EnvReader
import splice.core.util.LogSink
import splice.desktop.lane.ClaudeLaneLook
import splice.desktop.setup.DesktopLook
import splice.diagnostics.doctor.ClaudeLaneRead
import splice.diagnostics.doctor.DaemonAnswers
import splice.diagnostics.doctor.DoctorCommand
import splice.diagnostics.doctor.DoctorFixes
import splice.diagnostics.doctor.ExecutableReads
import splice.diagnostics.doctor.JoinedGatewaysRead
import splice.diagnostics.doctor.LocalRuntimeTransport
import splice.diagnostics.doctor.ToolsRead
import splice.diagnostics.doctor.codemode.CodeModeHostRead
import splice.diagnostics.doctor.codemode.CodeModeHostReading
import splice.diagnostics.doctor.codemode.CodeModePreflight
import splice.diagnostics.probe.LocalProbeInputs
import splice.setup.capability.CapabilityLook
import splice.setup.capability.CapabilityTools
import splice.share.server.JoinedGateways
import splice.share.server.ServerLogins
import splice.topology.TopologyStatePaths
import splice.upstream.codemode.availability.CodeModeAvailability
import splice.upstream.transport.JdkLocalHttp

internal object DoctorWiring {
    private val probeInputs = LocalProbeInputs()

    // Code mode's host in THIS build, asked of the artifact a turn opens it from, so the doctor and a turn agree.
    private val codeModeHost = CodeModeHostRead {
        val artifact = NativeHostArtifact()
        val missing = (artifact.availability() as? CodeModeAvailability.Unavailable)?.reason
        CodeModeHostReading(missing, anotherBuildHolds = artifact.pinnedForThisMachine())
    }

    // One doctor for the console's /api/doctor polls, built on the first one.
    private val console by lazy { command() }

    /** `splice check-code-mode`: the same reading, alone, for an installer that asks a jar before it goes live. */
    fun codeModePreflight(): CodeModePreflight = CodeModePreflight(codeModeHost, TerminalOutput(::println))

    fun command(): DoctorCommand = DoctorCommand(
        output = TerminalOutput(::println),
        errors = TerminalOutput(System.err::println),
        jar = LifecycleWiring.jar,
        local = LocalRuntimeTransport { key, provider, env ->
            JdkLocalHttp(probeInputs.headers(provider, probeInputs.bearer(key, provider, env)))
        },
        reads = ExecutableReads(
            lane = ClaudeLaneRead { topology, env ->
                val paths = TopologyStatePaths(env).of(topology)
                val log = LogSink { System.err.print(it) }
                val wrapped = WrapProfile(paths).head().status().isWrapped
                ClaudeLaneLook(topology, paths, log, claudeWrapped = wrapped).reading()
                    .copy(desktop = DesktopLook(paths, env, log).reading())
            },
            // The required seatd, and the optional programs splice works beside (Claude Desktop, agy, Codex, systemd for
            // the MCP hub), read where the executable keeps them.
            tools = ToolsRead { topology, env ->
                CapabilityTools(CapabilityLook(env).read(topology, askSeatd = true)).readings()
            },
            codeModeHost = codeModeHost,
            joined = JoinedGatewaysRead { topology, env ->
                JoinedGateways(ServerLogins(TopologyStatePaths(env).of(topology).serverLoginsDir)).readings(topology)
            },
        ),
    )

    /** The console's /api/doctor body: the `--json` report under the daemon's own environment, reading
     *  the daemon from the [answers] it took in process (V4-230). */
    fun consoleJson(answers: DaemonAnswers): String = console.reportJson(EnvReader(System::getenv), answers)

    /** V4-220 item 4: the fixes the console runs, over the SAME doctor and environment [consoleJson]
     *  reports from, so a fix and the rows that asked for it resolve every path alike. */
    fun fixes(): DoctorFixes = DoctorFixes(console, EnvReader(System::getenv))
}
