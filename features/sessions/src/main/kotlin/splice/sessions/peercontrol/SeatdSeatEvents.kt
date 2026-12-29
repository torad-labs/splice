// NEW: Dec 20, 2026 — the daemon's one subscription to seatd's events, which every reader of seats shares. Before it
// the daemon learned which seats run by spawning `seatd list --by none --json` (about 100 ms of CPU and a 47 KB answer
// on a machine with 132 seats): every 10 s for the peer supervisor, and twice more for each GET /api/peers or MCP
// list_peers. Measured on a live daemon that day: 12 lists a minute, and a peer whose seat ended stayed registered till
// the next tick.
//
// One `seatd subscribe --all --json --until-stdin-closes` for the whole daemon, as seatd's lead asked (seatd fans every
// subscriber's events out on its main thread and allows 64 in all). Its peers sit in many seats of no one group, so a
// group subscription cannot cover them, and one `seatd wait` per seat would be a process per peer. Output events are
// dropped before they are parsed. The view starts from one `seatd list` once seatd accepts, and then follows `spawned`,
// `activity` and `exit`; `diverged` (the subscriber fell behind) and a new subscription re-read the list. A seat a
// `spawned` event adds lacks the folder and session seatd lists, so a reader that needs those lists once more; a reader
// that needs only which seats run never does.
//
// seatd is not everyone's: with no seatd installed, or one whose `subscribe` takes no `--all` (a usage error,
// exit 2), nothing subscribes and every reader lists as before ([held] is null). A connection that ends (exit 4 on a
// seatd restart) subscribes again, after a pause that doubles while seatd keeps refusing, up to a minute; until then
// readers list as before.
package splice.sessions.peercontrol

import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.runInterruptible
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import splice.core.json.SpliceJson
import splice.core.perf.OutcomeTag
import splice.core.process.ProcessTree
import splice.core.util.EnvReader
import splice.core.util.HandledFailures
import splice.core.util.JsonScalars
import splice.core.util.LogSink
import splice.sessions.peerhost.SEATD_JSON_FLAG
import splice.storage.install.SeatdOnMachine
import splice.storage.process.ProcessRunner
import splice.upstream.Waiter
import splice.upstream.codemode.ProcessDispatchers
import splice.upstream.codemode.ProcessWaiter
import java.io.BufferedReader
import java.io.IOException
import java.util.concurrent.TimeUnit

// why: seatd's usage exit (`seatd help`): a seatd whose subscribe takes no --all or --until-stdin-closes.
private const val SEATD_USAGE_EXIT = 2

// why: a seatd that refuses says so and exits at once; a program still running after this is no refusal of seatd's.
private const val REFUSAL_EXIT_MS = 2_000L

// why: a refused subscription waits this, doubled per refusal in a row; a restarting seatd is back within a second.
private const val RESUBSCRIBE_FIRST_MS = 1_000L

// why: a seatd that stays down is asked again once a minute, which costs one process start.
private const val RESUBSCRIBE_MAX_MS = 60_000L

// why: 2^6 s already passes the one-minute ceiling.
private const val RESUBSCRIBE_MAX_SHIFT = 6

// why: exits are read by one collector at a time; a burst of seat ends past this waits for it, never drops.
private const val EXIT_BUFFER = 64

// why: the event seatd sends ~50 times a second across a machine's terminal seats, which no reader here wants.
private const val OUTPUT_EVENT = "\"event\":\"output\""

// why: seatd's word that events were lost, after which only a new list says which seats run.
private const val DIVERGED_EVENT = "diverged"

/** Where a reader finds the subscription, when one holds the seats: read at each call, since the daemon starts it
 *  after the routes are built. */
public fun interface SeatdHeldSeats {
    public fun held(): SeatdSeatEvents?
}

/** Starts the one subscription's program, or answers null when this machine has no seatd. */
public fun interface SeatdSubscribe {
    public fun start(): Process?
}

/** `seatd subscribe --all --json --until-stdin-closes` from the seatd this machine runs (SeatdOnMachine). */
public class ProcessSeatdSubscribe(private val env: EnvReader) : SeatdSubscribe {
    override fun start(): Process? {
        val seatd = SeatdOnMachine(env).find()?.seatd ?: return null
        return ProcessRunner().pipe(
            listOf(seatd.toString(), "subscribe", "--all", SEATD_JSON_FLAG, "--until-stdin-closes"),
        )
    }
}

/** The seats seatd runs, as its events keep them, for every reader of the daemon. */
public class SeatdSeatEvents(
    /** Lists with `seatd list` itself; never a bridge that asks this. */
    private val lister: SeatdPeerBridge,
    private val subscribe: SeatdSubscribe,
    private val log: LogSink,
    private val io: CoroutineDispatcher = ProcessDispatchers().io(),
    private val waiter: Waiter = ProcessWaiter(),
) {
    private val json = SpliceJson.ignoreUnknown
    private val lock = Any()
    private val view = HashMap<String, SeatdSeat>()
    private val refreshing = Mutex()
    private val ended = MutableSharedFlow<String>(extraBufferCapacity = EXIT_BUFFER)

    /** Events taken while a list is read, applied again over its answer; null while no list is being read. */
    private var sinceList: MutableList<SeatEvent>? = null

    @Volatile private var subscribed = false

    /** This seatd takes no `subscribe --all`: nothing asks it again until the daemon restarts. */
    @Volatile private var unsupported = false

    /** The view no longer says which seats run: a new subscription, or seatd said this one fell behind. */
    @Volatile private var namesStale = true

    /** A seat was added from its `spawned` event, which carries no folder or session. */
    @Volatile private var detailsStale = true

    /** Each seat that ended, as seatd said it. */
    public val exits: SharedFlow<String> = ended

    /** Every seat with what `seatd list` says of it, or null while no subscription holds them. */
    public suspend fun seats(): List<SeatdSeat>? {
        if (!subscribed) return null
        if (namesStale || detailsStale) refresh()
        return synchronized(lock) { view.values.toList() }.takeIf { subscribed && !namesStale }
    }

    /** The names of the seats that run, or null while no subscription holds them. */
    public suspend fun liveSeatNames(): Set<String>? {
        if (!subscribed) return null
        if (namesStale) refresh()
        val live = synchronized(lock) { view.values.filter { it.alive }.mapTo(HashSet()) { it.seat } }
        return live.takeIf { subscribed && !namesStale }
    }

    /** Holds the subscription until the daemon stops: subscribes, follows, and subscribes again when it ends. Returns
     *  when this machine's seatd cannot be subscribed to at all, and readers list as before. */
    public suspend fun run() {
        var refusals = 0
        while (!unsupported) {
            when (subscribeOnce()) {
                Held.ABSENT -> return
                Held.UNSUPPORTED -> {
                    unsupported = true
                    log("[seatd] this seatd has no `subscribe --all`; peers' seats are read with `seatd list`\n")
                    return
                }
                Held.ENDED -> refusals = 1
                Held.REFUSED -> if (refusals++ == 0) {
                    log("[seatd] seatd refused the event subscription; seats are listed until it takes one\n")
                }
            }
            waiter.wait(minOf(RESUBSCRIBE_MAX_MS, RESUBSCRIBE_FIRST_MS shl minOf(refusals - 1, RESUBSCRIBE_MAX_SHIFT)))
        }
    }

    private suspend fun subscribeOnce(): Held {
        val process = try {
            subscribe.start() ?: return Held.ABSENT
        } catch (failure: IOException) {
            HandledFailures.record("seatd_seat_events.start", failure, log)
            return Held.REFUSED
        }
        return coroutineScope {
            // A blocked read of a pipe ignores an interrupt; ending the program is what ends the read.
            val reaper = launch { closeOnCancel(process) }
            try {
                follow(process, process.inputStream.bufferedReader(Charsets.UTF_8))
            } finally {
                subscribed = false
                reaper.cancel()
                ProcessTree(process).kill()
            }
        }
    }

    private suspend fun closeOnCancel(process: Process) {
        try {
            awaitCancellation()
        } finally {
            ProcessTree(process).kill()
        }
    }

    private suspend fun follow(process: Process, reader: BufferedReader): Held {
        val first = line(reader)
        if (first == null || !accepted(first)) {
            val exited = runInterruptible(io) {
                process.outputStream.close()
                process.waitFor(REFUSAL_EXIT_MS, TimeUnit.MILLISECONDS)
            }
            return if (exited && process.exitValue() == SEATD_USAGE_EXIT) Held.UNSUPPORTED else Held.REFUSED
        }
        // A list asked for before this subscription may have missed what came between the two.
        take(SeatEvent(DIVERGED_EVENT, null, JsonObject(emptyMap())))
        subscribed = true
        log("[seatd] following seat events\n")
        while (true) {
            val next = line(reader) ?: return Held.ENDED
            if (OUTPUT_EVENT !in next) parse(next)?.let { take(it) }
        }
    }

    private suspend fun line(reader: BufferedReader): String? = try {
        runInterruptible(io) { reader.readLine() }
    } catch (failure: IOException) {
        HandledFailures.record("seatd_seat_events.read", failure)
        null
    }

    private fun accepted(line: String): Boolean {
        val reply = JsonScalars.objectOrNull(json, line) ?: return false
        return (reply[OutcomeTag.OK.wire] as? JsonPrimitive)?.booleanOrNull == true
    }

    private fun parse(line: String): SeatEvent? {
        val event = JsonScalars.objectOrNull(json, line) ?: return null
        return SeatEvent(
            kind = JsonScalars.str(event, "event") ?: return null,
            seat = JsonScalars.str(event, "seat"),
            body = event,
        )
    }

    /** Lays [event] over the view, then tells a seat's end, waiting for a reader of [exits] with too many before him. */
    private suspend fun take(event: SeatEvent) {
        synchronized(lock) {
            sinceList?.add(event)
            apply(event)
        }
        if (event.kind == "exit" && event.seat != null) ended.emit(event.seat)
    }

    /** One event onto the view; the caller holds [lock]. */
    private fun apply(event: SeatEvent) {
        val seat = event.seat
        when {
            event.kind == DIVERGED_EVENT -> namesStale = true
            seat == null -> Unit
            event.kind == "spawned" -> {
                view[seat] = SeatdSeat(
                    seat = seat,
                    pid = JsonScalars.long(event.body, "pid"),
                    activity = JsonScalars.str(event.body, "activity"),
                    transport = SeatdSeat.Transport(io = JsonScalars.str(event.body, "io")),
                )
                detailsStale = true
            }
            event.kind == "exit" -> view[seat] = (view[seat] ?: SeatdSeat(seat)).copy(exited = true)
            event.kind == "activity" -> view[seat]?.let {
                view[seat] = it.copy(activity = JsonScalars.str(event.body, "activity") ?: it.activity)
            }
        }
    }

    /** Reads `seatd list` once for every reader waiting on it, and lays the events that came meanwhile over it. The view
     *  stays stale until the list is laid, so a reader that comes meanwhile waits here for it. A list that did not come,
     *  or whose reader ended first, leaves it stale for the next reader. */
    private suspend fun refresh() = refreshing.withLock {
        if (!namesStale && !detailsStale) return@withLock
        synchronized(lock) { sinceList = mutableListOf() }
        var listed: List<SeatdSeat>? = null
        try {
            listed = lister.listed()
        } finally {
            synchronized(lock) { lay(listed, sinceList.orEmpty()) }
        }
    }

    /** [listed] as the view, with the events that came [meanwhile] over it; the caller holds [lock]. */
    private fun lay(listed: List<SeatdSeat>?, meanwhile: List<SeatEvent>) {
        sinceList = null
        namesStale = listed == null
        detailsStale = listed == null
        if (listed != null) {
            view.clear()
            listed.forEach { view[it.seat] = it }
            meanwhile.forEach(::apply)
        }
    }

    private data class SeatEvent(val kind: String, val seat: String?, val body: JsonObject)

    /** How one subscription ended. */
    private enum class Held { ABSENT, UNSUPPORTED, REFUSED, ENDED }
}
