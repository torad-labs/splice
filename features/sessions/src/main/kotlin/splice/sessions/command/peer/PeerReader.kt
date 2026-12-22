package splice.sessions.command.peer

import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.put
import splice.core.terminal.TerminalOutput
import splice.core.util.JsonScalars
import splice.daemonclient.command.ControlAnswer
import splice.daemonclient.command.ControlRequest
import splice.daemonclient.command.JSON_SWITCH
import splice.daemonclient.command.VerbArgsParser
import splice.daemonclient.command.VerbExit
import splice.upstream.Ticker
import splice.upstream.codemode.ProcessTicker
import java.net.URLEncoder

// why: spec 5, `inbox --follow` polls every 2 s: quick enough to read as live, and one loopback GET each time.
private const val FOLLOW_INTERVAL_MS = 2_000L

// why: an inbox read without --limit sends none, and the daemon's own default page size applies.
private const val NO_LIMIT = 0L

/** The `--as` verbs that read: `inbox` and `status`. */
internal class PeerReader(
    private val call: PeerCall,
    private val out: TerminalOutput,
    private val err: TerminalOutput,
    private val ticker: Ticker = ProcessTicker(),
) {
    private val lines = PeerLines(out)

    /** `inbox --as <name> [--after N] [--limit N] [--ack] [--json] [--follow]`. */
    suspend fun inbox(args: List<String>): Int? {
        val parsed = VerbArgsParser(setOf("--as", "--after", "--limit"), setOf("--ack", JSON_SWITCH, "--follow"))
            .parse(args)?.takeIf { it.words.isEmpty() }
        val window = parsed?.let { window(it.values) }
        if (parsed == null || window == null) return null
        val key = call.peerKey(parsed.values["--as"]) ?: return VerbExit.REFUSED
        return poll(InboxRead(key, window.after, window.limit, parsed.switches))
    }

    /** `status --as <name> <msgId> [--json]`: the send's outcome, then its receipt or `no problem reported`. `--json`
     *  prints the record the daemon stored for the send, as it answered it, on one line. */
    fun status(args: List<String>): Int? {
        val parsed = VerbArgsParser(setOf("--as"), setOf(JSON_SWITCH)).parse(args)
        val msgId = parsed?.words?.singleOrNull() ?: return null
        val key = call.peerKey(parsed.values["--as"]) ?: return VerbExit.REFUSED
        val path = "/api/peers/self/sent/${URLEncoder.encode(msgId, Charsets.UTF_8)}"
        return when (val answer = call.call(ControlRequest("GET", path), key)) {
            is ControlAnswer.Exit -> answer.code
            is ControlAnswer.Ok -> {
                if (JSON_SWITCH in parsed.switches) out.line(answer.body.toString()) else lines.status(answer.body)
                VerbExit.DONE
            }
        }
    }

    private suspend fun poll(read: InboxRead): Int {
        var after = read.after
        var code: Int? = null
        while (code == null) {
            when (val answer = page(read, after)) {
                is ControlAnswer.Exit -> code = answer.code
                is ControlAnswer.Ok -> {
                    val next = JsonScalars.long(answer.body, "next") ?: after
                    code = show(read, answer.body, next)
                    after = next
                    if (code == null && !ticker.awaitTick(FOLLOW_INTERVAL_MS)) code = VerbExit.DONE
                }
            }
        }
        return code
    }

    /** Where a read starts and how many it asks for, or null when either flag is not a whole number it accepts. */
    private fun window(values: Map<String, String>): InboxWindow? {
        val after = whole(values["--after"], absent = 0L, least = 0L)
        val limit = whole(values["--limit"], absent = NO_LIMIT, least = 1L)
        return if (after == null || limit == null) null else InboxWindow(after, limit)
    }

    /** [absent] when the flag is missing; null when it is there but not a whole number of at least [least]. */
    private fun whole(text: String?, absent: Long, least: Long): Long? =
        if (text == null) absent else text.toLongOrNull()?.takeIf { it >= least }

    private fun page(read: InboxRead, after: Long): ControlAnswer {
        val query = buildString {
            append("/api/peers/self/inbox?after=").append(after)
            if (read.limit != NO_LIMIT) append("&limit=").append(read.limit)
        }
        return call.call(ControlRequest("GET", query), read.key)
    }

    /** Prints one page and acks it when asked; the exit code when the read is over, or null to keep following. */
    private fun show(read: InboxRead, page: JsonObject, next: Long): Int? {
        val items = (page["items"] as? JsonArray).orEmpty().map { it.jsonObject }
        if (JSON_SWITCH in read.switches) out.line(page.toString()) else items.forEach { lines.record(it) }
        val refused = if ("--ack" in read.switches && items.isNotEmpty()) acknowledge(read.key, next) else null
        return refused ?: if ("--follow" in read.switches) null else VerbExit.DONE
    }

    /** Marks everything through [through] read; an exit code when the daemon refused. */
    private fun acknowledge(key: String, through: Long): Int? {
        val body = buildJsonObject { put("through", through) }
        return when (val answer = call.call(ControlRequest("POST", "/api/peers/self/inbox/ack", body), key)) {
            is ControlAnswer.Exit -> answer.code
            is ControlAnswer.Ok -> {
                if (JsonScalars.long(answer.body, "read") == null) err.line("splice peer: the ack was not confirmed")
                null
            }
        }
    }
}
