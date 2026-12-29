// NEW: Oct 19, 2026 (docs/specs/peer-messaging.md 5): `splice peer`, the verbs that register, list, revoke and rotate
// peers, set their webhooks, and send and read as one of them. Every verb is a call on the daemon's control plane: the
// management verbs present the management key, and the `--as` verbs present the peer's own key from its file.
//
// Dec 21, 2026 (docs/peers.md, "Message a session on another machine"): `send <peer>@<machine>` from a shell with no
// peer bound and no `--as`, and `list --machine <machine>`, go to that machine's share listener (PeerTailnetVerbs).
//
// Dec 21, 2026 (docs/peers.md, "Sessions on your other machines"): from such a shell, `send <name>` asks the daemon
// where the plain name is (`POST /api/peers/locate`); a session on another machine is sent to straight, as above.
// A plain Claude Code session there is sent to by the session id the daemon names as its `to` (docs/specs/
// door-network.md decision 8, addendum of Dec 21, 2026).
package splice.sessions.command.peer

import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import splice.core.terminal.TerminalOutput
import splice.core.util.EnvReader
import splice.core.util.JsonScalars
import splice.daemonclient.LocalDaemon
import splice.daemonclient.command.ControlAnswer
import splice.daemonclient.command.ControlAsk
import splice.daemonclient.command.ControlRequest
import splice.daemonclient.command.JSON_SWITCH
import splice.daemonclient.command.VerbArgs
import splice.daemonclient.command.VerbArgsParser
import splice.daemonclient.command.VerbExit
import splice.sessions.command.hook.HarnessHook
import splice.sessions.command.hook.StreamTerminal
import splice.share.client.PeerDestination
import java.nio.file.Path

// why: recipient, task, revision and text, all positional.
private const val UPDATE_WORDS = 4
private const val PURGE_SWITCH = "--purge"

// The flag that points `splice peer list` at another machine of the tailnet by its Tailscale name.
private const val MACHINE_FLAG = "--machine"

/** `splice peer <verb>`. [out] is stdout, [err] stderr, so `--json | jq` never reads a refusal. */
internal class PeerCommand(
    private val out: TerminalOutput,
    private val err: TerminalOutput,
    private val env: EnvReader,
    private val stdin: PeerStdin,
    private val terminal: StreamTerminal,
    private val tailnet: PeerTailnetVerbs = PeerTailnetVerbs(env, out, err),
) {
    private val call = PeerCall(env, err)
    private val ask = ControlAsk(call, out)
    private val reader = PeerReader(call, out, err)
    private val hooks = HarnessHook(stdin::read, terminal, err)

    suspend fun run(args: List<String>): Int {
        val verb = args.firstOrNull().orEmpty()
        val rest = args.drop(1)
        val code = when (verb) {
            "register", "attach", "list", "prune", "revoke", "rotate", "webhook" -> manage(verb, rest)
            "send", "inbox", "status", "update", "updates" -> asPeer(verb, rest)
            "mcp" -> PeerMcpStdio(env, err).run(rest, out)
            "codex" -> PeerCodexCommand(call, out, env, hooks).run(rest)
            "limit" -> PeerLimitCommand(call, out).run(rest)
            else -> null
        }
        if (code == null) err.line("usage: splice peer $PEER_USAGE")
        return code ?: VerbExit.BAD_USAGE
    }

    /** The verbs that present the management key. */
    private suspend fun manage(verb: String, rest: List<String>): Int? = when (verb) {
        "register" -> PeerRegisterVerb(call, out, err, env).run(rest)
        "attach" -> PeerAttachVerb(call, out, err, env, hooks).run(rest)
        "list" -> list(rest)
        "prune" -> prune(rest)
        "revoke" -> revoke(rest)
        "rotate" -> rotate(rest)
        else -> webhook(rest)
    }

    /** The `--as` verbs, which present the peer's own key. */
    private suspend fun asPeer(verb: String, rest: List<String>): Int? = when (verb) {
        "send" -> send(rest)
        "inbox" -> reader.inbox(rest)
        "update", "updates" -> progress(verb, rest)
        else -> reader.status(rest)
    }

    private fun progress(verb: String, args: List<String>): Int? {
        val parsed = VerbArgsParser(setOf("--as"), setOf(JSON_SWITCH)).parse(args) ?: return null
        val words = parsed.words
        val path = "/api/peers/self/updates"
        val request = when {
            verb == "updates" && words.size <= 1 -> {
                val query = words.singleOrNull()?.let { "?task=${ask.segment(it)}" }.orEmpty()
                ControlRequest("GET", path + query)
            }
            verb == "update" && words.size == UPDATE_WORDS -> progressPost(path, words)
            else -> return null
        }
        val key = call.peerKey(parsed.values["--as"]) ?: return VerbExit.REFUSED
        return ask.finish(call.call(request, key), JSON_SWITCH in parsed.switches) { it.toString() }
    }

    private fun progressPost(path: String, words: List<String>): ControlRequest {
        val (to, task, revision) = words
        val text = words.last()
        val body = buildJsonObject {
            put("to", to)
            put("task", task)
            put("revision", revision)
            put("text", if (text == "-") stdin.read() else text)
        }
        return ControlRequest("POST", path, body)
    }

    private suspend fun list(args: List<String>): Int? {
        val parsed = VerbArgsParser(setOf(MACHINE_FLAG), setOf(JSON_SWITCH)).parse(args)?.takeIf { it.words.isEmpty() }
            ?: return null
        // Another machine's sessions, read from its share listener: no key here is presented there.
        parsed.values[MACHINE_FLAG]?.let { return tailnet.list(it, JSON_SWITCH in parsed.switches) }
        // The peers are printed a line each as they are read, which leaves the call no line of its own to print.
        return ask.managed(ControlRequest("GET", "/api/peers"), JSON_SWITCH in parsed.switches) { reply ->
            PeerLines(out).peers(reply)
            JsonScalars.str(reply, "coordination")?.let { err.line(it) }
            null
        }
    }

    private fun prune(args: List<String>): Int? {
        val parsed = VerbArgsParser(setOf("--stale-days"), setOf(PURGE_SWITCH, "--dry-run", JSON_SWITCH))
            .parse(args)?.takeIf { it.words.isEmpty() } ?: return null
        val staleDays = parsed.values["--stale-days"]?.let { it.toLongOrNull()?.takeIf { n -> n >= 1L } ?: return null }
        val dryRun = "--dry-run" in parsed.switches
        val body = buildJsonObject {
            staleDays?.let { put("staleDays", it) }
            if (PURGE_SWITCH in parsed.switches) put("purge", true)
            if (dryRun) put("dryRun", true)
        }
        return ask.managed(ControlRequest("POST", "/api/peers/prune", body), JSON_SWITCH in parsed.switches) { reply ->
            val retired = (reply["retired"] as? JsonArray).orEmpty().map(JsonScalars::strOrEmpty)
            val pruned = (reply["pruned"] as? JsonArray).orEmpty().map(JsonScalars::strOrEmpty)
            val total = retired + pruned
            if (total.isEmpty()) {
                "no stale peers"
            } else {
                val verb = if (dryRun) "would prune" else "pruned"
                "$verb ${total.size}: ${total.joinToString(", ")}"
            }
        }
    }

    private fun revoke(args: List<String>): Int? {
        val parsed = VerbArgsParser(emptySet(), setOf(PURGE_SWITCH)).parse(args)
        val name = parsed?.words?.singleOrNull() ?: return null
        val purge = PURGE_SWITCH in parsed.switches
        return ask.managed(ControlRequest("DELETE", "/api/peers/${ask.segment(name)}?purge=$purge")) { "revoked $name" }
    }

    private fun rotate(args: List<String>): Int? {
        val name = args.singleOrNull()?.takeUnless { it.startsWith("--") } ?: return null
        val rotated = ControlRequest("POST", "/api/peers/${ask.segment(name)}/rotate")
        return ask.managed(rotated) { JsonScalars.str(it, "keyFile") }
    }

    /** `webhook set <name> <url> [--bearer-file F]`, `webhook clear <name>` and `webhook test <name>`. */
    private fun webhook(args: List<String>): Int? {
        val parsed = VerbArgsParser(setOf("--bearer-file"), emptySet()).parse(args)
        val words = parsed?.words.orEmpty()
        val name = words.getOrNull(1)
        if (parsed == null || name == null) return null
        val url = words.drop(2).singleOrNull()
        // A set takes one URL and may take a bearer file; a clear or a test takes the name alone.
        val form = when {
            url != null -> "${words[0]} url"
            words.size == 2 && parsed.values.isEmpty() -> words[0]
            else -> ""
        }
        return webhookVerb(form, "/api/peers/${ask.segment(name)}/webhook", url, parsed.values["--bearer-file"])
    }

    private fun webhookVerb(form: String, path: String, url: String?, bearerFile: String?): Int? = when (form) {
        "set url" -> webhookSet(path, url.orEmpty(), bearerFile)
        "clear" -> ask.managed(ControlRequest("DELETE", path)) { "cleared" }
        "test" -> ask.managed(ControlRequest("POST", "$path/test")) { reply -> PeerLines(out).webhookTest(reply) }
        else -> null
    }

    private fun webhookSet(path: String, url: String, bearerFile: String?): Int {
        val body = buildJsonObject {
            put("url", url)
            bearerFile?.let { put("bearerFile", Path.of(it).toAbsolutePath().normalize().toString()) }
        }
        return ask.managed(ControlRequest("PUT", path, body)) { reply ->
            "${JsonScalars.str(reply, "url")}\n  secret file ${JsonScalars.str(reply, "secretFile")}"
        }
    }

    /** `send --as <name> [--id ID] [--pid P [--proc-start S]] <to> <text|->`: an id makes the send idempotent, and a
     *  pid pins it to the process its target was resolved to. A `<peer>@<machine>` target from a caller with no peer
     *  bound and no `--as` goes straight to that machine, as from `shell@<this machine>`. */
    private suspend fun send(args: List<String>): Int? {
        val parsed = VerbArgsParser(PeerSendFlags.VALUED, setOf(JSON_SWITCH)).parse(args)
        val words = parsed?.words?.takeIf { it.size == 2 && PeerSendFlags.valid(parsed.values) } ?: return null
        val text = if (words[1] == "-") stdin.read() else words[1]
        straight(words[0], text, parsed)?.let { return it }
        val key = call.peerKey(parsed.values["--as"]) ?: return VerbExit.REFUSED
        val body = PeerSendFlags.body(words[0], text, parsed.values)
        val answer = call.call(ControlRequest("POST", "/api/peers/self/send", body), key)
        val json = JSON_SWITCH in parsed.switches
        if (json && answer is ControlAnswer.Exit) answer.body?.let { out.line(it.toString()) }
        return ask.finish(answer, json) { JsonScalars.str(it, "msgId") }
    }

    /** A send with no `--as` to [to] on another machine, from a caller with no peer bound: sent there straight, and its
     *  exit code. Null when the daemon sends it instead: under `--as`, to a local target, or from a bound peer, which
     *  sends as itself. */
    private suspend fun straight(to: String, text: String, parsed: VerbArgs): Int? =
        if ("--as" in parsed.values) {
            null
        } else {
            straight(to, text, parsed.values, JSON_SWITCH in parsed.switches)
        }

    private suspend fun straight(to: String, text: String, flags: Map<String, String>, json: Boolean): Int? =
        when (val destination = tailnet.destination(to)) {
            is PeerDestination.Machine -> if (call.bound()) {
                null
            } else {
                tailnet.send(destination, text, flags, json)
            }
            is PeerDestination.Malformed -> {
                err.line("splice peer: ${destination.reason}")
                VerbExit.BAD_USAGE
            }
            is PeerDestination.Here -> if (call.bound()) null else located(destination.target, text, flags, json)
        }

    /** A plain [to] from a caller with no peer bound: the daemon says where it is. A session on another of the
     *  owner's machines is sent to straight, as from this machine's shell; several, or none, are the daemon's refusal
     *  and its exit code. Null when a session here has the name, or the daemon cannot be asked with the management
     *  key, and the send goes on as it always did. */
    private suspend fun located(to: String, text: String, flags: Map<String, String>, json: Boolean): Int? {
        val key = LocalDaemon(env, err).key() ?: return null
        val asked = ControlRequest("POST", "/api/peers/locate", buildJsonObject { put("to", to) })
        return when (val answer = call.call(asked, key)) {
            is ControlAnswer.Exit -> answer.code
            is ControlAnswer.Ok -> {
                val peer = JsonScalars.str(answer.body, "peer")
                val machine = JsonScalars.str(answer.body, "machine")
                if (peer == null || machine == null) {
                    null
                } else {
                    val wire = JsonScalars.str(answer.body, "to") ?: peer
                    tailnet.send(PeerDestination.Machine(peer, machine, wire), text, flags, json)
                }
            }
        }
    }
}
