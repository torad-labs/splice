// NEW: peers on the tailnet (docs/peers.md, "Message a session on another machine", Dec 21, 2026). The two `splice
// peer` verbs that go straight to another machine's share listener, with no daemon in between: a send from a shell or
// an unregistered session (no peer bound, no `--as`), which arrives there as `shell@<this machine>`, and the list of
// the sessions another machine's peers may be addressed by. A bound peer's send goes through the daemon, which sends as
// that peer.
package splice.sessions.command.peer

import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.put
import splice.core.terminal.TerminalOutput
import splice.core.topology.ShareConfig
import splice.core.util.Cancellables
import splice.core.util.EnvReader
import splice.core.util.HandledFailures
import splice.core.util.JsonScalars
import splice.core.util.LogSink
import splice.core.wire.HttpStatus
import splice.daemonclient.command.ControlAnswer
import splice.daemonclient.command.ControlLine
import splice.daemonclient.command.VerbExit
import splice.share.client.PeerDestination
import splice.share.client.PeerDestinations
import splice.share.client.TailnetPeerClient
import splice.share.client.TailnetPeerReply
import splice.share.server.MACHINE_NAME_PATTERN
import splice.share.server.ShareMachine
import splice.share.server.TailnetIdentity
import splice.share.server.TailnetNames
import splice.share.server.TailscaleCli
import splice.topology.TopologyLoader
import splice.upstream.codemode.ProcessDispatchers

/** The peer routes of another machine's share listener: a message posted to them, and the sessions they list. */
internal interface RemotePeerRoutes {
    suspend fun send(machine: String, port: Int, body: JsonObject): TailnetPeerReply

    suspend fun list(machine: String, port: Int): TailnetPeerReply
}

/** The real ones, at the tailnet address a machine's name resolves to. */
internal class TailnetPeerRoutes(
    private val io: CoroutineDispatcher,
    private val names: TailnetNames,
) : RemotePeerRoutes {
    private val client by lazy { TailnetPeerClient(io, names = names) }

    override suspend fun send(machine: String, port: Int, body: JsonObject): TailnetPeerReply =
        client.send(machine, port, body)

    override suspend fun list(machine: String, port: Int): TailnetPeerReply = client.list(machine, port)
}

/** `splice peer send <peer>@<machine>` with no peer bound, and `splice peer list --machine <machine>`. */
internal class PeerTailnetVerbs(
    private val env: EnvReader,
    private val out: TerminalOutput,
    private val err: TerminalOutput,
    private val identity: TailnetIdentity = TailnetIdentity(TailscaleCli(env)),
    private val routes: RemotePeerRoutes = TailnetPeerRoutes(ProcessDispatchers().io(), identity),
) {
    private val destinations by lazy {
        PeerDestinations(identity, ShareMachine(LogSink { }).name())
    }
    private val machineName = Regex(MACHINE_NAME_PATTERN)

    /** Where [to] sends; a target with no `@` is local at once. */
    fun destination(to: String): PeerDestination = if ('@' !in to) PeerDestination.Here(to) else destinations.route(to)

    /** [text] to [remote] with no sender named: the other machine shows it as from `shell@<this machine>`. It names
     *  [PeerDestination.Machine.to], a plain session's id where the daemon found one. */
    suspend fun send(remote: PeerDestination.Machine, text: String, id: String?, json: Boolean): Int {
        val body = buildJsonObject {
            put("to", remote.to)
            put("text", text)
            id?.let { put("id", it) }
        }
        return finish(routes.send(remote.machine, port(), body), json) { JsonScalars.str(it, "msgId") }
    }

    /** The sessions on [machine] a message may be addressed to, a line each: `<name>@<machine>`, up or down, and how
     *  they receive. */
    suspend fun list(machine: String, json: Boolean): Int {
        val name = machine.lowercase()
        if (!machineName.matches(name)) {
            err.line("splice peer: --machine takes the other machine's Tailscale name, one label such as build-box")
            return VerbExit.BAD_USAGE
        }
        return finish(routes.list(name, port()), json) { reply ->
            val peers = (reply["peers"] as? JsonArray).orEmpty().map { it.jsonObject }
            if (peers.isEmpty()) out.line("no peers on $name")
            peers.forEach { peer -> out.line(listed(peer, name)) }
            null
        }
    }

    private fun listed(peer: JsonObject, machine: String): String {
        val name = JsonScalars.str(peer, "name").orEmpty()
        val alive = if (peer["alive"] == JsonPrimitive(true)) "alive" else "down"
        val display = JsonScalars.str(peer, "displayName")?.takeIf { it.isNotBlank() && it != name }
        val details = listOfNotNull(
            display?.let { "name: $it" },
            JsonScalars.str(peer, "seat")?.takeIf { it.isNotBlank() && it != name }?.let { "seat: $it" },
            JsonScalars.str(peer, "transport")?.let { "transport: $it" },
        )
        val more = if (details.isEmpty()) "" else "  (${details.joinToString(", ")})"
        return "$name@$machine  $alive$more"
    }

    /** The other machine's answer printed as a daemon's is: [line]'s text or the JSON for a 2xx, the reason and the
     *  exit code for anything else. */
    private fun finish(reply: TailnetPeerReply, json: Boolean, line: ControlLine): Int {
        val answer = when (reply) {
            is TailnetPeerReply.Unavailable -> refused(reply.status, reply.reason, null, json)
            is TailnetPeerReply.Answered -> if (reply.status in HttpStatus.OK..HttpStatus.MAX_SUCCESS) {
                ControlAnswer.Ok(reply.body)
            } else {
                val reason = JsonScalars.str(reply.body, "error") ?: "the other machine answered ${reply.status}"
                refused(reply.status, reason, reply.body, json)
            }
        }
        return when (answer) {
            is ControlAnswer.Exit -> answer.code
            is ControlAnswer.Ok -> {
                val text = if (json) answer.body.toString() else line(answer.body)
                text?.let { out.line(it) }
                VerbExit.DONE
            }
        }
    }

    private fun refused(status: Int, reason: String, body: JsonObject?, json: Boolean): ControlAnswer {
        err.line("splice peer: $reason ($status)")
        if (json) body?.let { out.line(it.toString()) }
        return ControlAnswer.Exit(VerbExit.refused(status), body)
    }

    /** `[share] port` from splice.toml, where every machine of the person's runs its share listener; the default
     *  when the file says none or cannot be read. */
    private fun port(): Int = Cancellables.runCatchingCancellable {
        TopologyLoader.read(TopologyLoader.configPath(env)).share.port
    }.getOrElse { failure ->
        HandledFailures.record("cli.peer.tailnet.share_port", failure)
        ShareConfig().port
    }
}
