// NEW: V4-173 — `splice wire <head> [--last N] [--json]`: the upstream request bodies a head sent,
// exactly as it sent them. The operator's question (2026-09-20): "we're a proxy man, how aren't we
// able to check the system prompt from the requests?" — until this row nothing kept a body past
// its round. The head keeps them only when its operator opted in ([heads.KEY.overrides] wireTap =
// N), in memory, and serves them on its own port under the management key (GET /wire), so this
// verb needs the daemon up and the key file readable, unlike `splice logs`. Each record prints one
// header line and then the body string verbatim; --json prints the head's payload as served.
//
// A diagnostics slice since LAYOUT-01: the operator's read of what a head sent. It reaches the head
// through integrations/daemon-client (the management key, the loopback GET) and the head's port
// through integrations/topology; the lines leave through TerminalOutput.
package splice.diagnostics.wire

import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.jsonObject
import splice.core.json.SpliceJson
import splice.core.terminal.BOLD
import splice.core.terminal.DIM
import splice.core.terminal.RESET
import splice.core.terminal.TerminalOutput
import splice.core.util.EnvReader
import splice.core.util.HandledFailures
import splice.core.util.JsonScalars
import splice.core.util.SafeFailureText
import splice.core.wire.ProbeHttpReply
import splice.daemonclient.DaemonSettings
import splice.daemonclient.MgmtKeyFile
import splice.daemonclient.MgmtKeyRead
import splice.topology.TopologyLoader
import java.io.IOException
import java.net.HttpURLConnection
import java.time.Instant

private const val WIRE_USAGE = "usage: splice wire <head> [--last N] [--json]"

private data class WireTarget(val port: Int, val path: String, val key: String)

/** `splice wire`. [output] is stdout, [errors] stderr: `--json | jq` must never read a refusal. */
public class WireCommand(
    private val output: TerminalOutput,
    private val errors: TerminalOutput,
    private val http: WireFetch = DaemonWireFetch(),
) {
    private val json = SpliceJson.ignoreUnknown
    private val grammar = WireArgs()
    private val daemonSettings = DaemonSettings(errors)

    public fun wire(args: List<String>, envReader: EnvReader): Boolean {
        val opts = grammar.parse(args)
            ?: return fail("unknown or malformed arguments ${args.joinToString(" ")}\n$WIRE_USAGE")
        val target = target(opts.head, opts.last, envReader) ?: return false
        val url = "http://127.0.0.1:${target.port}${target.path}"
        return report(opts, target.port, http.request("GET", url, target.key))
    }

    /** Where to ask and what to present: a legacy head's own port, or the control plane's `/api/heads/<key>/wire` for
     *  a gateway provider, with the management key. */
    private fun target(head: String, last: Int, envReader: EnvReader): WireTarget? {
        val (port, wirePath) = resolveEndpoint(head, last, envReader) ?: return null
        val key = mgmtKey(envReader) ?: return null
        return WireTarget(port, wirePath, key)
    }

    /** The management key, or null with the reason printed: the route takes nothing else. */
    private fun mgmtKey(envReader: EnvReader): String? = when (val read = MgmtKeyFile().read(envReader)) {
        is MgmtKeyRead.Present -> read.key
        MgmtKeyRead.Absent -> fail("no management key yet; the daemon mints it on first launch").let { null }
        is MgmtKeyRead.Unreadable -> fail("management key unreadable: ${read.reason}").let { null }
    }

    /** What the head answered, in the head's own words when it refused. */
    private fun report(opts: WireOpts, port: Int, reply: ProbeHttpReply?): Boolean = when (reply?.status) {
        null -> fail("head ${opts.head} is not answering on :$port. Is the daemon running? (splice status)")
        HttpURLConnection.HTTP_OK -> printPayload(reply.body, opts.json)
        HttpURLConnection.HTTP_NOT_FOUND -> fail(JsonScalars.str(parse(reply.body), "error") ?: reply.body)
        else -> fail("head ${opts.head} answered ${reply.status}: ${reply.body}")
    }

    /** The head's port or the control plane's provider wire route from the topology, read-only. */
    private fun resolveEndpoint(head: String, last: Int, envReader: EnvReader): Pair<Int, String>? {
        val path = TopologyLoader.configPath(envReader)
        val topology = try {
            TopologyLoader.read(path)
        } catch (unreadable: IOException) {
            return fail("cannot read $path: ${SafeFailureText.render(unreadable)}").let { null }
        }
        val cfg = topology.heads[head]
        if (cfg != null) return cfg.port to "/wire?last=$last"
        val providerKey = head.removePrefix("providers.")
        if (providerKey in topology.providers) {
            val controlPort = daemonSettings.controlPort(topology, envReader)
            return controlPort to "/api/heads/$head/wire?last=$last"
        }
        val known = (topology.heads.keys + topology.providers.keys).distinct().joinToString(", ")
        fail("no head or provider named '$head' in $path (configured: $known)")
        return null
    }

    private fun printPayload(body: String, raw: Boolean): Boolean {
        if (raw) {
            output.line(body)
            return true
        }
        val payload = parse(body) ?: return notPayload(body)
        val records = records(payload) ?: return notPayload(body)
        val keep = JsonScalars.strOrEmpty(payload["keep"])
        val head = JsonScalars.strOrEmpty(payload["key"])
        output.line(
            "${BOLD}splice wire $head$RESET $DIM(${records.size}/$keep kept upstream bodies, oldest first)$RESET",
        )
        if (records.isEmpty()) output.line("  ${DIM}no upstream request since the daemon started$RESET")
        records.forEach(::printRecord)
        return true
    }

    private fun notPayload(body: String): Boolean =
        fail("head answered something that is not the wire payload: $body")

    /** The payload's records; null when it has none to read or one of them is not an object. */
    private fun records(payload: JsonObject): List<JsonObject>? =
        (payload["records"] as? JsonArray)?.takeIf { all -> all.all { it is JsonObject } }?.map { it.jsonObject }

    private fun printRecord(record: JsonObject) {
        val ts = JsonScalars.long(record, "ts")?.let { Instant.ofEpochMilli(it) } ?: "?"
        val session = JsonScalars.str(record, "session") ?: "-"
        val compact = if (JsonScalars.str(record, "compact") == "true") " compact" else ""
        val body = JsonScalars.strOrEmpty(record["body"])
        output.line("")
        val model = JsonScalars.strOrEmpty(record["model"])
        val size = body.toByteArray().size
        output.line("$BOLD── $ts$RESET  session=$session  model=$model$compact  ${DIM}$size bytes$RESET")
        output.line(body)
    }

    /** The body as a JSON object; null when it is not one, because callers print a non-JSON body verbatim (V4-173). */
    private fun parse(text: String): JsonObject? = try {
        json.parseToJsonElement(text).jsonObject
    } catch (failure: IllegalArgumentException) {
        HandledFailures.record("wire_command.parse_json", failure)
        null
    }

    private fun fail(message: String): Boolean {
        errors.line("splice wire: $message")
        return false
    }
}
