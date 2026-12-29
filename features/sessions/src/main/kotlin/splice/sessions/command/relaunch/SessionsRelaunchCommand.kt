// Key rotation (Oct 26, 2026): `splice sessions relaunch`, run after `splice rotate-key` until it passes. A session
// splice launched before the key helper holds its turn key in ANTHROPIC_AUTH_TOKEN, which a rotated management key
// strands, and a session's hosted MCP servers hold the MCP key its launch handed it, which the rotation replaces (PR
// #247's fifth review). Each such session still running on a splice head is relaunched there by the daemon, one at a
// time: ended in its terminal and resumed by its own id on the command and the model it runs on, whose launch hands it
// the helper and the MCP key in force (SessionContinue.relaunch). The daemon leaves a working session, one waiting on
// an answer, one holding words the person has not sent and one holding a feedback draft not yet sent where they are,
// and this command does not relaunch the session it runs in. Each session left is named with why, and the run fails
// while any is left, so it is run again until it passes. Which sessions hold such a key is SessionKeys': a planted
// token counts only when it is one of splice's keys, so a head that forwards the person's own login and a LAN node's
// planted word are neither relaunched nor left (PR #247 review round 4). No key is printed: the management key goes
// only into the request's Authorization header, and a session's token is only compared. door-sessions (Nov 20, 2026):
// a session splice launched on a door, this machine's or another machine's, is taken with the sessions on heads, named
// by the words `splice sessions` uses (`door`, `door on <machine>`), and left with the command its launch recorded to
// resume it by hand.
package splice.sessions.command.relaunch

import kotlinx.serialization.json.JsonObject
import splice.client.mcp.McpKeyHolders
import splice.core.config.UserHome
import splice.core.json.SpliceJson
import splice.core.terminal.TerminalOutput
import splice.core.util.EnvReader
import splice.core.util.JsonScalars
import splice.core.wire.HttpStatus
import splice.daemonclient.ControlPlaneClient
import splice.daemonclient.ControlReply
import splice.daemonclient.LocalDaemon
import splice.daemonclient.MgmtKeyRead
import splice.daemonclient.PostReading
import splice.sessions.http.moves.MoveIdentity
import splice.sessions.list.LocalSessions
import splice.sessions.registry.ProcessEnvironment
import splice.sessions.registry.SessionAvailability
import splice.sessions.registry.SessionRecord
import splice.sessions.registry.SessionSource
import splice.storage.config.RetiredKeys
import splice.topology.TopologyStatePaths
import java.net.URLEncoder

private const val VERB = "splice sessions relaunch"

// why: recheck the original clients on the same cadence as the session board, without holding any pane.
private const val IDLE_POLL_MS = 5_000L

// why: the daemon answers once the client has exited and come back on its command, or has gone back where it was when
// it did not, two arrival waits of 45 s at most; past this it is not answering
private const val RELAUNCH_MS = 180_000

private const val OLDER_DAEMON = "the daemon that is running is older than this splice and can't relaunch a session. " +
    "Run `splice restart` so it runs this splice, then `splice sessions relaunch` again"
private const val MGMT_KEY_REFUSED = "the daemon refused the management key on disk, as it does when the file " +
    "changed after it started. Run `splice restart`, then `splice sessions relaunch` again"

/** `splice sessions relaunch`. [ancestors] names the processes this command runs under, a session among them. */
internal class SessionsRelaunchCommand(
    private val env: EnvReader,
    private val out: TerminalOutput,
    err: TerminalOutput,
    private val local: LocalSessions = LocalSessions(err, VERB),
    private val sessions: SessionSource = local.joined(env),
    private val environment: ProcessEnvironment = ProcessEnvironment(),
    private val ancestors: Ancestors = Ancestors {
        generateSequence(ProcessHandle.current()) { it.parent().orElse(null) }.map { it.pid() }.toSet()
    },
) {
    private val identity = MoveIdentity()
    private val json = SpliceJson.ignoreUnknown
    private val daemon = LocalDaemon(env, err)

    private val waitingFor = mutableMapOf<String, String>()

    /** The pids of this process and every process above it. */
    fun interface Ancestors {
        public fun pids(): Set<Long>
    }

    /** How one ask ended: relaunched, left where it is, or a daemon that is asked nothing more. */
    private enum class Asked { RELAUNCHED, LEFT, STOP, DEFER }

    public fun run(whenIdle: Boolean = false): Int {
        val listing = sessions.list()
        val unlisted = listing.error
        if (unlisted != null) {
            // a registry that could not be listed is no evidence that no session holds a key
            stop("the session registry could not be listed (${local.shown(unlisted)})")
            return 1
        }
        val onHeads = listing.sessions.filter(::launchedBySplice)
        return if (onHeads.isEmpty()) nothingToDo() else relaunchHolders(onHeads, whenIdle)
    }

    /** Each session in [onHeads] that holds a key the rotation strands is relaunched, but the one this command runs in.
     *  A token is splice's only when it is one of its keys, so the management key is read before any token is. */
    private fun relaunchHolders(onHeads: List<SessionRecord>, whenIdle: Boolean): Int {
        val key = managementKey() ?: return 1
        val state = TopologyStatePaths(env).current()
        val keys = SessionKeys(environment, key, RetiredKeys(state), McpKeyHolders(state.stateDir), UserHome.dir(env))
        val read = onHeads.associateWith { keys.of(pidOf(it)) }
        // what was not read: the process is gone, or not this user's, or macOS hides its environment
        read.forEach { (record, held) ->
            held.unread?.let {
                out.line(
                    "  could not read $it of ${shown(record)}, so whether it holds one of splice's keys is not known",
                )
            }
        }
        val unread = read.values.count { it.unread != null }
        val planted = read.filterValues { it == SessionKeys.Held.YES }.keys.toList()
        if (planted.isEmpty() && unread == 0) return nothingToDo()
        val own = ancestors.pids()
        val (mine, others) = planted.partition { pidOf(it) in own }
        mine.forEach(::ownSession)
        val relaunched = relaunchAll(key, others, whenIdle)
        return summary(relaunched, left = planted.size - relaunched, unread)
    }

    private fun nothingToDo(): Int {
        out.line(
            "$VERB: no running session splice launched holds one of splice's keys; nothing to do.",
        )
        return 0
    }

    /** The run's last line. It fails while any session is left, or could not be read, so it is run again until it
     *  passes. */
    private fun summary(relaunched: Int, left: Int, unread: Int): Int {
        val rest = listOfNotNull(
            "left $left unresolved. Use `$VERB --when-idle` to wait for active clients without stopping them"
                .takeIf { left > 0 },
            "could not read $unread, named above, which may still hold one of splice's keys".takeIf { unread > 0 },
        ).ifEmpty { listOf("no running session holds one of splice's keys any more") }
        out.line("$VERB: relaunched $relaunched; ${rest.joinToString("; ")}.")
        return if (left + unread == 0) 0 else 1
    }

    /** A running session splice launched on a head or on a door (door-sessions), which a relaunch starts again. */
    private fun launchedBySplice(record: SessionRecord): Boolean = record.availability != SessionAvailability.GONE &&
        record.launchedOn != null && record.sessionId != null && record.process.pid != null

    private fun pidOf(record: SessionRecord): Long = checkNotNull(record.process.pid)

    /** This command runs in it: its relaunch would end the client waiting on this command's answer. */
    private fun ownSession(record: SessionRecord) {
        val id = local.shown(checkNotNull(record.sessionId))
        out.line(
            "  left ${shown(record)} where it is: this command runs in it. Relaunch it from another session, or " +
                "exit it and ${local.resumed(record.route, id)}",
        )
    }

    /** Each relaunch asked in turn, and the count the daemon relaunched. */
    private fun relaunchAll(key: String, records: List<SessionRecord>, whenIdle: Boolean): Int {
        val port = daemon.controlPort()
        val waiting = records.toMutableList()
        var relaunched = 0
        while (waiting.isNotEmpty()) {
            val each = waiting.iterator()
            while (each.hasNext()) {
                val record = each.next()
                when (ask(port, key, record, whenIdle)) {
                    Asked.RELAUNCHED -> relaunched++
                    Asked.LEFT -> Unit
                    Asked.STOP -> return relaunched
                    Asked.DEFER -> continue
                }
                each.remove()
            }
            if (waiting.isNotEmpty()) Thread.sleep(IDLE_POLL_MS)
        }
        return relaunched
    }

    private fun managementKey(): String? = when (val read = daemon.mgmtKey()) {
        is MgmtKeyRead.Present -> read.key
        is MgmtKeyRead.Unreadable -> null.also { stop("the management key is unreadable (${read.reason})") }
        is MgmtKeyRead.Absent -> null.also { stop("the daemon has no management key yet") }
    }

    /** The key goes only into the request's Authorization header. */
    private fun ask(port: Int, key: String, record: SessionRecord, whenIdle: Boolean): Asked {
        val id = URLEncoder.encode(checkNotNull(record.sessionId), Charsets.UTF_8).replace("+", "%20")
        val owner = URLEncoder.encode(checkNotNull(identity.owner(record.process)), Charsets.UTF_8)
        val url = "http://127.0.0.1:$port/api/sessions/$id/relaunch?owner=$owner"
        return when (val reading = ControlPlaneClient.post(url, key, "{}", RELAUNCH_MS)) {
            is PostReading.Answered -> answered(record, reading.reply, whenIdle)
            PostReading.NotConnected -> stop("the daemon didn't answer on port $port")
            PostReading.CutAfterSending -> uncertain(record)
        }
    }

    private fun waiting(record: SessionRecord, why: String): Asked {
        if (waitingFor.put(checkNotNull(record.sessionId), why) != why) {
            out.line("  waiting for ${shown(record)}: ${local.shown(why)}. Ctrl-C cancels the wait.")
        }
        return Asked.DEFER
    }

    private fun uncertain(record: SessionRecord): Asked {
        val listing = sessions.list()
        val running = listing.sessions.filter { it.sessionId == record.sessionId && launchedBySplice(it) }
        val result = when {
            listing.error != null -> "the registry could not be read"
            running.any { it.process.sameAs(record.process) } -> "the original client is still listed"
            running.isNotEmpty() -> "a different client is now listed"
            else -> "the session is not yet listed"
        }
        out.line("  ${shown(record)} lost its reply. Relaunch unconfirmed, $result. Check `splice sessions`.")
        return Asked.LEFT
    }

    private fun canWait(record: SessionRecord, body: JsonObject?, whenIdle: Boolean): Boolean =
        whenIdle && JsonScalars.str(body, "when_idle") == "true" &&
            JsonScalars.str(body, "owner") == identity.owner(record.process)

    private fun answered(record: SessionRecord, reply: ControlReply, whenIdle: Boolean): Asked {
        val body = JsonScalars.objectOrNull(json, reply.body)
        val error = JsonScalars.str(body, "error")
        return when {
            canWait(record, body, whenIdle) -> waiting(record, error.orEmpty())
            reply.status == HttpStatus.OK -> Asked.RELAUNCHED.also { out.line("  relaunched ${shown(record)}") }
            reply.status == HttpStatus.UNAUTHORIZED -> stop(MGMT_KEY_REFUSED)
            // a daemon without the route answers 404 with no error of its own
            reply.status == HttpStatus.NOT_FOUND && error == null -> stop(OLDER_DAEMON)
            else -> left(record, error ?: "the daemon answered HTTP ${reply.status}")
        }
    }

    /** The daemon left it where it is, and why. It is relaunched by a later run, or by hand where splice cannot reach
     *  its terminal. */
    private fun left(record: SessionRecord, why: String): Asked {
        val id = local.shown(checkNotNull(record.sessionId))
        out.line(
            "  left ${shown(record)} unresolved: ${local.shown(why)}. " +
                "To resume after exit, ${local.resumed(record.route, id)}",
        )
        return Asked.LEFT
    }

    private fun stop(why: String): Asked {
        out.line("$VERB: $why. Nothing more was relaunched.")
        return Asked.STOP
    }

    /** Its name and id, and where it runs in the words `splice sessions` prints: its head, `door`, or
     *  `door on <machine>`. */
    private fun shown(record: SessionRecord): String {
        val id = local.shown(record.sessionId.orEmpty())
        val name = record.name?.let(local::shown)?.takeIf { it.isNotBlank() }
        val place = local.placed(record.route).orEmpty()
        return (if (name == null) id else "$name ($id)") + " on $place"
    }
}
