// NEW: multi-harness peer auto-registration (docs/peers.md). `splice peer attach`: harness-agnostic owner-bound peer
// registration and env/hook helper so standalone CLI harnesses (`agy`, `codex`, or custom wrappers/hooks) attach once
// with automatic owner-exit retirement and optional `eval`-able env exports (`--env`).
package splice.sessions.command.peer

import splice.core.mcp.McpHarness
import splice.core.terminal.TerminalOutput
import splice.core.util.EnvReader
import splice.core.util.JsonScalars
import splice.daemonclient.command.ControlAnswer
import splice.daemonclient.command.ControlRequest
import splice.daemonclient.command.JSON_SWITCH
import splice.daemonclient.command.VerbArgs
import splice.daemonclient.command.VerbArgsParser
import splice.daemonclient.command.VerbExit
import splice.sessions.command.hook.HarnessHook
import splice.sessions.command.hook.HookLook
import splice.sessions.command.hook.SilentTerminal
import splice.sessions.peer.codex.NativeProcess
import splice.sessions.peer.store.PeerOwnerProcesses
import splice.sessions.peer.store.PeerStore
import splice.sessions.peerhost.AgyDesktopInbox
import splice.sessions.peerhost.DEFAULT_ATTACH_PREFIX
import splice.sessions.peerhost.DESKTOP_PEER_BRIDGE
import splice.sessions.peerhost.MAX_ATTACH_NAME_LEN
import splice.sessions.peerhost.PeerAttachNames
import splice.sessions.peerhost.PeerRegistrationBody
import splice.sessions.peerhost.ResolvedPeer
import splice.sessions.peerhost.agyBridgeOwner
import java.nio.file.Path

private const val ENV_SWITCH = "--env"
private const val HARNESS_FLAG = "--harness"
private const val ATTACH_NAME_FLAG = "--name"

// why: 8 lowercase hex/alnum characters match the peer target prefix length and avoid collisions per session.
private const val SESSION_SUFFIX_CHARS = 8

/** `splice peer attach [<name>] [--name NAME] [--cwd DIR] [--send-to A,B] [--owner PID] [--harness NAME]
 *  [--env] [--json] [--hook]`. */
internal class PeerAttachVerb(
    private val call: PeerCall,
    private val out: TerminalOutput,
    private val err: TerminalOutput,
    private val env: EnvReader,
    private val hooks: HarnessHook,
    private val processes: PeerOwnerProcesses = PeerOwnerProcesses(),
) {
    private val names = PeerAttachNames()
    private val parser = VerbArgsParser(
        valued = setOf(ATTACH_NAME_FLAG, "--cwd", "--send-to", "--owner", HARNESS_FLAG),
        standalone = setOf(ENV_SWITCH, JSON_SWITCH, HOOK_FLAG),
    )

    fun run(args: List<String>): Int? {
        val parsed = parser.parse(args)
        val look = hooks.look(parsed?.switches?.contains(HOOK_FLAG) == true || HOOK_FLAG in args)
        return if (parsed == null || hasConflictingNames(parsed)) look.refuseUsage() else attach(parsed, look)
    }

    private fun hasConflictingNames(parsed: VerbArgs): Boolean =
        parsed.words.size > 1 || (parsed.words.isNotEmpty() && ATTACH_NAME_FLAG in parsed.values)

    private fun attach(parsed: VerbArgs, look: HookLook): Int = when (val plan = planAttach(parsed, look)) {
        is AttachPlan.Refused -> refuse(plan.reason, look)
        is AttachPlan.Ready -> submit(parsed, look, plan)
    }

    private fun planAttach(parsed: VerbArgs, look: HookLook): AttachPlan {
        val harness = parsed.values[HARNESS_FLAG]?.takeIf(String::isNotBlank)
        if (harness != null && processes.isPlainShell(harness)) {
            return AttachPlan.Refused(
                "--harness cannot be a plain shell ($harness); pass a harness binary or --owner <pid>",
            )
        }
        val extra = PeerRegistrationBody().extraPrograms(env, processes) + listOfNotNull(harness)
        val pid = parsed.values["--owner"]
        val resolved = resolveOwner(pid, extra) ?: return AttachPlan.Refused("--owner $pid is not a running process")
        val explicitName = explicitName(parsed)
        return resolved.refusal(explicitName) ?: AttachPlan.Ready(
            name = resolved.desktop?.owned?.name ?: deriveName(explicitName, harness, resolved, look),
            cwd = resolveCwd(parsed, look),
            owner = resolved.process,
            harness = McpHarness.AGY.definition.wire.takeIf {
                resolved.program == McpHarness.AGY.wire || resolved.program == DESKTOP_PEER_BRIDGE
            },
            nativeInbox = resolved.program == DESKTOP_PEER_BRIDGE,
        )
    }

    private fun explicitName(parsed: VerbArgs): String? =
        parsed.words.firstOrNull() ?: parsed.values[ATTACH_NAME_FLAG]?.takeIf(String::isNotBlank)

    private fun resolveCwd(parsed: VerbArgs, look: HookLook): String =
        parsed.values["--cwd"] ?: look.directory ?: Path.of("").toAbsolutePath().normalize().toString()

    private fun submit(parsed: VerbArgs, look: HookLook, plan: AttachPlan.Ready): Int {
        val body = PeerRegistrationBody().buildOwned(
            plan.name,
            parsed.values + ("--cwd" to plan.cwd),
            plan.owner,
            nativeInbox = plan.harness?.let { plan.nativeInbox },
            harness = plan.harness,
        )
        val key = call.managementKey() ?: return look.keep(VerbExit.REFUSED)
        return when (val answer = call.call(ControlRequest("POST", "/api/peers", body), key)) {
            is ControlAnswer.Exit -> look.keep(answer.code)
            is ControlAnswer.Ok -> {
                report(look, parsed, answer, plan.owner)
                look.keep(VerbExit.DONE)
            }
        }
    }

    private fun resolveOwner(explicitPid: String?, extra: Set<String>): ResolvedOwner? {
        if (explicitPid != null) {
            val captured = explicitPid.toLongOrNull()?.let(processes::capture) ?: return null
            return ResolvedOwner(program = null, process = captured)
        }
        val ancestor = processes.harnessAncestor(extra, agyBridgeOwner)
        val desktop = ancestor?.takeIf { it.launcher != null || it.program == DESKTOP_PEER_BRIDGE }
            ?.let { AgyDesktopInbox().find(PeerStore(call.settingsDir()), it) }
        val native = desktop?.owned
        return ResolvedOwner(
            program = if (native == null) ancestor?.program else DESKTOP_PEER_BRIDGE,
            process = native?.owner ?: ancestor?.process,
            desktop = desktop,
        )
    }

    private fun refuse(message: String, look: HookLook): Int {
        err.line(message)
        return if (look.active) VerbExit.REFUSED else VerbExit.BAD_USAGE
    }

    private fun deriveName(
        explicit: String?,
        harness: String?,
        owner: ResolvedOwner,
        look: HookLook,
    ): String {
        val given = explicit ?: env(PEER_NAME_ENV)?.takeIf(String::isNotBlank)
        if (given != null) return given
        val prefix = names.sanitize(harness ?: owner.program ?: DEFAULT_ATTACH_PREFIX)
            .ifEmpty { DEFAULT_ATTACH_PREFIX }
            .take(MAX_ATTACH_NAME_LEN - SESSION_SUFFIX_CHARS - 2)
        val sessionSeed = look.sessionId?.let(names::sanitize)?.take(SESSION_SUFFIX_CHARS)
            ?.takeIf(String::isNotEmpty)
        val fallbackPid = ProcessHandle.current().parent().map { it.pid() }.orElse(ProcessHandle.current().pid())
        val pidSeed = (owner.process?.pid ?: fallbackPid).toString()
        return names.build(prefix, sessionSeed ?: pidSeed)
    }

    private fun report(look: HookLook, parsed: VerbArgs, answer: ControlAnswer.Ok, owner: NativeProcess?) {
        val sink = if (look.active) SilentTerminal else out
        val reply = answer.body
        when {
            look.active -> PeerHookExports(reply).appendTo(env("CLAUDE_ENV_FILE"), err)
            ENV_SWITCH in parsed.switches -> PeerHookExports(reply).lines().forEach(sink::line)
            JSON_SWITCH in parsed.switches -> sink.line(reply.toString())
            else -> {
                sink.line("attached ${JsonScalars.str(reply, "name")}")
                sink.line("  session id  ${JsonScalars.str(reply, "sessionId")}")
                sink.line("  key file    ${JsonScalars.str(reply, "keyFile")}")
                sink.line("  socket      ${JsonScalars.str(reply, "socket") ?: "not yet: the peer is still starting"}")
                sink.line("  owner       ${owner?.let { "pid ${it.pid}" } ?: "none"}")
            }
        }
    }
}

private data class ResolvedOwner(
    val program: String?,
    val process: NativeProcess?,
    val desktop: ResolvedPeer? = null,
) {
    fun refusal(explicitName: String?): AttachPlan.Refused? = when {
        desktop != null && desktop.owned == null ->
            AttachPlan.Refused("multiple native peers match the Desktop launcher")
        desktop?.owned != null && explicitName != null && explicitName != desktop.owned?.name ->
            AttachPlan.Refused("the Desktop launcher already owns a different peer")
        process == null && explicitName == null ->
            AttachPlan.Refused("no recognized harness process found; pass --owner <pid> or --name <name>")
        else -> null
    }
}

private sealed class AttachPlan {
    data class Refused(val reason: String) : AttachPlan()

    data class Ready(
        val name: String,
        val cwd: String,
        val owner: NativeProcess?,
        val harness: String?,
        val nativeInbox: Boolean,
    ) : AttachPlan()
}
