// NEW: seatd-backed Claude Code launcher with native peer env handoff, human-vs-agent brief routing, and profiles.
package splice.app.cli.launch

import splice.accounts.availability.LaunchAvailabilityCheck
import splice.accounts.availability.LaunchAvailabilityWarning
import splice.app.cli.peer.PEER_NAME_ENV
import splice.app.cli.session.PeerLookupOutcome
import splice.app.cli.session.PeerSendOutcome
import splice.app.cli.session.SEATD_MISSING_MESSAGE
import splice.app.cli.session.SeatStartMode
import splice.app.cli.session.SeatStartRequest
import splice.app.cli.session.SeatdInvocation
import splice.app.cli.session.SeatdReply
import splice.core.terminal.TerminalOutput
import splice.core.topology.CLAUDE_SPLICE_COMMAND
import splice.core.util.JsonScalars
import splice.core.util.LocalTimeText
import java.nio.file.Path

/** Runs `splice launch claude ...` as a named `seatd` seat with native peer binding, or falls back directly. */
internal class ClaudeSeatLauncher(
    private val out: TerminalOutput,
    private val err: TerminalOutput,
    private val deps: LaunchDependencies,
    private val times: LocalTimeText = LocalTimeText(),
) {
    private val parser = LaunchArgsParser()
    private val availabilityCheck = LaunchAvailabilityCheck(times)

    fun launch(args: List<String>): Int = when (val parsed = parser.parse(args)) {
        is LaunchParseResult.Invalid -> {
            err.line("splice launch: ${parsed.message}")
            2
        }
        is LaunchParseResult.Parsed -> launchValidated(parsed.options)
    }

    private fun launchValidated(options: ClaudeLaunchOptions): Int {
        val profileError = checkProfile(options.profile)
        val shim = deps.shims.find()
        return when {
            profileError != null -> {
                err.line(profileError)
                1
            }
            shim == null -> {
                err.line("splice: launch shim not found at ${deps.shims.expectedPath()} (run install.sh)")
                1
            }
            else -> launchWithAvailabilityCheck(shim, options)
        }
    }

    private fun launchWithAvailabilityCheck(shim: Path, options: ClaudeLaunchOptions): Int {
        val warning = checkAvailability(options)
        if (warning != null) {
            err.line("splice launch: warning: ${warning.message}")
            if (options.failIfExhausted) {
                if (options.seat.json) out.line(LaunchOutput.formatExhaustedRefusalJson(warning))
                return 1
            }
        }
        val workDir = options.seat.workDir
            ?.let { Path.of(it).toAbsolutePath().normalize() }
            ?: deps.runtime.defaultWorkDir
        return dispatch(shim, workDir, options, warning)
    }

    private fun checkAvailability(options: ClaudeLaunchOptions): LaunchAvailabilityWarning? {
        val report = deps.availability.read() ?: return null
        return availabilityCheck.check(report, options.model)
    }

    private fun dispatch(
        shim: Path,
        workDir: Path,
        options: ClaudeLaunchOptions,
        warning: LaunchAvailabilityWarning?,
    ): Int = when {
        options.seat.direct -> launchDirect(shim, workDir, options)
        deps.seatd.binary() != null -> launchSeat(shim, workDir, options, warning)
        options.seat.requiresSeatd() -> {
            err.line("splice launch: $SEATD_MISSING_MESSAGE")
            1
        }
        else -> {
            err.line(
                "splice launch: seatd is not installed (run 'splice setup --update' or 'splice desktop on'); " +
                    "launching claude directly",
            )
            launchDirect(shim, workDir, options)
        }
    }

    private fun launchDirect(shim: Path, workDir: Path, options: ClaudeLaunchOptions): Int {
        val env = buildMap {
            put(SPLICE_HEAD_ENV, CLAUDE_SPLICE_COMMAND)
            options.profile?.let { put(SPLICE_LAUNCH_PROFILE_ENV, it) }
        }
        val result = deps.runtime.directRunner.run(
            SeatdInvocation(
                binary = shim,
                args = buildExtraArgs(options, includeModel = true, openingPrompt = null),
                env = env,
                workDir = workDir,
                inheritIo = true,
            ),
        )
        if (result.exitCode != 0 && result.stderr.isNotBlank()) err.line(result.stderr.trim())
        return result.exitCode
    }

    private fun launchSeat(
        shim: Path,
        workDir: Path,
        options: ClaudeLaunchOptions,
        warning: LaunchAvailabilityWarning?,
    ): Int {
        val seatName = options.seat.name ?: deps.names.generate(workDir)
        val peerCaller = deps.runtime.caller.isPeerBound()
        val useClaudeProfile = deps.shims.claudeOnPathIsSplice()
        val provider = if (useClaudeProfile) SEATD_CLAUDE_PROFILE else shim.toString()
        val openingPrompt = options.seat.brief.takeIf { !peerCaller }
        val peerBrief = options.seat.brief.takeIf { peerCaller }
        val attachNow = !options.seat.detach && peerBrief == null
        val seatEnv = buildMap {
            put(SPLICE_HEAD_ENV, CLAUDE_SPLICE_COMMAND)
            put(PEER_NAME_ENV, seatName)
            options.profile?.let { put(SPLICE_LAUNCH_PROFILE_ENV, it) }
        }
        val request = SeatStartRequest(
            name = seatName,
            provider = provider,
            workDir = workDir,
            model = options.model,
            env = seatEnv,
            mode = if (attachNow) SeatStartMode.ATTACH else SeatStartMode.DETACHED_JSON,
            extraArgs = buildExtraArgs(options, includeModel = !useClaudeProfile, openingPrompt = openingPrompt),
        )
        return if (attachNow) {
            attachOrFallback(request, shim, workDir, options)
        } else {
            launchBackground(request, options, peerBrief, openingPrompt != null, warning)
        }
    }

    private fun attachOrFallback(
        request: SeatStartRequest,
        shim: Path,
        workDir: Path,
        options: ClaudeLaunchOptions,
    ): Int {
        val reply = deps.seatd.start(request)
        val unavailable = reply is SeatdReply.Failed && reply.exitCode == SEATD_DAEMON_UNAVAILABLE_EXIT
        return if (unavailable && !options.seat.requiresSeatd()) {
            err.line("splice launch: seatd daemon is not running; launching claude directly")
            launchDirect(shim, workDir, options)
        } else {
            exitForReply(reply)
        }
    }

    private fun launchBackground(
        request: SeatStartRequest,
        options: ClaudeLaunchOptions,
        peerBrief: String?,
        hadPromptArg: Boolean,
        warning: LaunchAvailabilityWarning?,
    ): Int {
        val started = deps.seatd.start(request)
        if (started !is SeatdReply.Ok) return exitForReply(started)
        val pid = JsonScalars.long(started.result, "pid")
        val brief = when {
            peerBrief != null -> deliverPeerBrief(request.name, peerBrief)
            hadPromptArg -> BriefDelivery.PromptArg
            else -> BriefDelivery.None
        }
        if (!options.seat.detach) {
            if (brief is BriefDelivery.PeerFailed) err.line("splice launch: peer brief failed: ${brief.reason}")
            return exitForReply(deps.seatd.attach(request.name))
        }
        val peer = if (brief is BriefDelivery.PeerSent) {
            PeerLookupOutcome.Attached(null)
        } else {
            deps.peers.lookup(request.name)
        }
        emitDetached(DetachedLaunchSummary(request.name, request.workDir, options, pid, peer, brief, warning))
        return if (brief is BriefDelivery.PeerFailed) {
            err.line("splice launch: peer brief failed: ${brief.reason}")
            1
        } else {
            0
        }
    }

    private fun deliverPeerBrief(seatName: String, brief: String): BriefDelivery {
        var lastReason = "peer '$seatName' did not attach in time"
        for (attempt in 1..PEER_BRIEF_MAX_ATTEMPTS) {
            when (val sent = deps.peers.sendAsPeer(seatName, brief)) {
                is PeerSendOutcome.Sent -> return BriefDelivery.PeerSent(sent.msgId)
                is PeerSendOutcome.Failed -> return BriefDelivery.PeerFailed(sent.reason)
                is PeerSendOutcome.NotReady -> {
                    lastReason = sent.reason
                    if (attempt < PEER_BRIEF_MAX_ATTEMPTS) deps.runtime.pause.pauseMs(PEER_BRIEF_POLL_MS)
                }
            }
        }
        return BriefDelivery.PeerFailed("$lastReason; retry with 'splice peer send $seatName <text>'")
    }

    private fun emitDetached(summary: DetachedLaunchSummary) {
        if (summary.options.seat.json) {
            out.line(LaunchOutput.formatDetachedJson(summary))
            return
        }
        out.line(LaunchOutput.formatDetachedText(summary))
        if (summary.peer is PeerLookupOutcome.Unavailable) {
            err.line("splice launch: peer status unavailable (${summary.peer.reason})")
        }
    }

    private fun checkProfile(profile: String?): String? {
        if (profile == null) return null
        val known = deps.profiles.knownProfiles()
        return if (profile in known) null else LaunchOutput.missingProfileMessage(profile, known)
    }

    private fun buildExtraArgs(
        options: ClaudeLaunchOptions,
        includeModel: Boolean,
        openingPrompt: String?,
    ): List<String> = buildList {
        options.profile?.let {
            add("--profile")
            add(it)
        }
        val alreadyHasModel = options.extraArgs.any { it == "--model" || it.startsWith("--model=") }
        val forwardModel = options.model.takeIf { includeModel && !alreadyHasModel }
        forwardModel?.let {
            add("--model")
            add(it)
        }
        addAll(options.extraArgs)
        if (openingPrompt != null) {
            if (openingPrompt.startsWith("-")) add("--")
            add(openingPrompt)
        }
    }

    private fun exitForReply(reply: SeatdReply): Int = when (reply) {
        SeatdReply.MissingBinary -> {
            err.line("splice launch: $SEATD_MISSING_MESSAGE")
            1
        }
        is SeatdReply.Failed -> {
            err.line("splice launch: ${reply.reason}")
            if (reply.exitCode == 0) 1 else reply.exitCode
        }
        is SeatdReply.Ok -> 0
    }
}

private const val SEATD_CLAUDE_PROFILE = "claude"
private const val SPLICE_HEAD_ENV = "SPLICE_HEAD"
private const val SPLICE_LAUNCH_PROFILE_ENV = "SPLICE_LAUNCH_PROFILE"

// why: 20 polls at 250ms gives Claude Code's SessionStart hook up to 5 seconds to bind its native UDS socket.
private const val PEER_BRIEF_MAX_ATTEMPTS = 20

// why: 250ms poll interval keeps peer brief delivery responsive without spinning the control plane.
private const val PEER_BRIEF_POLL_MS = 250L

// why: seatd exits 4 (NO_TOKEN / transport unreachable) when the seatd daemon is not running on this host.
private const val SEATD_DAEMON_UNAVAILABLE_EXIT = 4
