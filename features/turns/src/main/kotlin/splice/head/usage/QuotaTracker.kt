// NEW: the head's latest quota windows — file truth plus an in-memory copy — fed from two sides:
// upstream response headers observed on a round (Anthropic's unified family on a passthrough head,
// the x-codex family on a Codex round) and the provider usage endpoints the app-side poller
// probes. Read by every client response (the unified headers Claude Code draws its bars from) and
// by the control plane (statusline, /api/usage).
package splice.head.usage

import splice.core.usage.QuotaAccount
import splice.core.usage.QuotaFull
import splice.core.usage.QuotaHeaderRead
import splice.core.usage.QuotaHeaders
import splice.core.usage.QuotaJson
import splice.core.usage.QuotaSnapshot
import splice.core.usage.QuotaStatus
import splice.core.util.Cancellables
import splice.core.util.DaemonLog
import splice.core.util.LogSink
import splice.core.util.SafeFailureText
import splice.core.util.WallClock
import splice.storage.io.SecureFile
import splice.upstream.retry.QuotaHeaderFamily
import splice.upstream.transport.CredentialQuotaReceiver
import java.nio.file.Files
import java.nio.file.Path
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicReference
import java.util.concurrent.locks.ReentrantLock
import kotlin.concurrent.withLock

/** Receives a timestamped quota reading for one proved credential. The key stays inside the process and state. */
public fun interface CredentialQuotaListener {
    public fun observed(key: String, snapshot: QuotaSnapshot)
}

public class QuotaTracker(
    private val file: Path,
    private val clock: WallClock = WallClock(System::currentTimeMillis),
    private val log: LogSink = LogSink(DaemonLog::write),
    private val extraFamily: QuotaHeaderFamily? = null,
    /** Names each reading's account in [file] and writes the reading to that account's own file too. */
    private val accounts: QuotaAccountFiles? = null,
    /** Where each change in this login's reading is kept, so a reading can be read back by the hour. */
    private val history: QuotaHistory? = null,
    /** Construction-time hooks: who to notify of a credential reading, and the record listeners. */
    hooks: QuotaHooks = QuotaHooks(),
) : CredentialQuotaReceiver {
    private val codec = QuotaJson()
    private val headers = QuotaHeaders(clock)
    private val latest = AtomicReference<QuotaSnapshot?>(readFile())
    private val writes = ReentrantLock()
    private val retired = AtomicBoolean(false)

    /** Removed members retain in-flight observations in memory, but cannot recreate a deleted folder. */
    public fun retire() {
        writes.withLock { retired.set(true) }
    }

    private val credentialListener: CredentialQuotaListener? = hooks.credentialListener

    // One tracker can feed more than one route (a legacy head and the gateway's runtime for the same provider share it),
    // and each wakes its own held turns, so each registers here and none replaces another's.
    private val allowedListeners = CopyOnWriteArrayList<Runnable>()

    /** Hears a reading turn allowed, one naming no spent window after one that did or after none: a limit a turn holds
     *  for may have lifted (failure-handling slice 5). */
    public fun whenAllowed(listener: Runnable) {
        allowedListeners += listener
    }

    private val recordedListener = AtomicReference<Runnable?>(hooks.onRecorded)

    /** Hears each reading once it is kept: a login weighs it against its plan holds (PlanHold.weigh). */
    public fun onRecorded(listener: Runnable) {
        recordedListener.set(listener)
    }

    public fun snapshot(): QuotaSnapshot? = latest.get()

    /** The newest reading wins, by the time it was read ([QuotaSnapshot.updatedAt]) and not by the order it got here:
     *  the usage poll and a turn's headers arrive on different threads, and a poll that read the provider before a
     *  turn did must not replace the turn's reading. Persisted at once: a snapshot arrives at most once per round or
     *  per poll. A provider's answer that it has no usage for the account ([QuotaSnapshot.answeredEmpty]) replaces
     *  the older reading rather than leaving it drawn as current, and keeps its time so a page can say the provider
     *  sends none (Oct 10, 2026). */
    public fun record(reading: QuotaSnapshot) {
        if (reading.isEmpty && !reading.answeredEmpty) return
        // Named before the lock: the login's own code answers this, and a slow answer must hold no other reading.
        val named = accounts?.current()
        val turnedAllowed = writes.withLock { keep(reading, named) } ?: return
        if (turnedAllowed) {
            allowedListeners.forEach(Runnable::run)
        }
        recordedListener.get()?.run()
    }

    /** Under [writes], so memory, the files and the history always hold the same reading. Null for a reading older
     *  than the one held, which changes nothing; otherwise whether [reading] turned the head allowed. */
    private fun keep(reading: QuotaSnapshot, named: Pair<QuotaAccount, Path>?): Boolean? {
        val before = latest.get()
        if (before != null && before.updatedAt > reading.updatedAt) return null
        val snapshot =
            if (reading.answeredEmpty) QuotaSnapshot(updatedAt = reading.updatedAt) else reading.keepingModelsOf(before)
        latest.set(snapshot)
        if (!retired.get()) {
            val text = codec.encode(snapshot, named?.first)
            listOfNotNull(file, named?.second).forEach { target ->
                Cancellables.runCatchingCancellable { SecureFile.writeAtomic0600(target, text) }
                    .onFailure { log("[quota] $target write FAILED (${SafeFailureText.render(it)})\n") }
            }
            history?.kept(snapshot, text)
        }
        return turnsAllowed(before, reading)
    }

    /** A reading turns allowed when the one before it named a spent window, or there was none to name one. */
    private fun turnsAllowed(before: QuotaSnapshot?, reading: QuotaSnapshot): Boolean {
        val now = clock()
        val wasFull = before?.currentAt(now) == null || before.fullAt(now) != null
        return wasFull && !reading.isEmpty && reading.currentAt(now) != null && reading.fullAt(now) == null
    }

    /** This head's history under [login]'s name, for a login that joins the head while it runs. */
    public fun historyFor(login: String): QuotaHistory? = history?.forLogin(login)

    /** V4-452: the window the CURRENT reading names fully used, and its reset ([QuotaSnapshot.fullAt]). A reading,
     *  never a refusal: surfaces print it beside a head that stays ready. */
    public fun full(): QuotaFull? = latest.get()?.fullAt(clock())

    /** Upstream response headers of the round that just completed. A no-op for the common case
     *  of an upstream that sends neither family. */
    public fun observe(read: QuotaHeaderRead) {
        observe(null, read)
    }

    override fun observe(key: String?, headers: QuotaHeaderRead) {
        val snapshot = this.headers.fromUpstream(headers) ?: extraFamily?.snapshot(headers, clock) ?: return
        record(snapshot)
        if (key != null) credentialListener?.observed(key, snapshot)
    }

    /** What every client response carries so Claude Code's rate_limits show this head's windows: the
     *  current ones only (V4-327). The response's headers go out before its round reaches the
     *  upstream, so the first response after a restart would otherwise carry the snapshot the last
     *  run persisted as if it were now. */
    public fun clientHeaders(): Map<String, String> =
        latest.get()?.currentAt(clock())?.let(headers::forClient).orEmpty()

    /** V4-51: the REFUSAL variant, for the admission-side 429 V4-50 sends. Same family, with
     *  `-status: rejected` and the plain `anthropic-ratelimit-unified-reset` naming
     *  [resetEpochSeconds] — the member Claude Code's withRetry reads off a 429 to decide WHEN to
     *  come back, as opposed to how full a bucket is.
     *
     *  A head with no tracked snapshot still states the refusal, because the deadline is the whole
     *  message and the window members are optional; [resetEpochSeconds] null simply omits the
     *  deadline rather than inventing one. */
    public fun clientHeadersRejected(resetEpochSeconds: Long?): Map<String, String> =
        headers.forClient(latest.get()?.currentAt(clock()) ?: QuotaSnapshot(), QuotaStatus.REJECTED, resetEpochSeconds)

    // V4-151 (DR-60 class law): only PROVEN absence — NoSuch with no NOFOLLOW entry — is the quiet
    // no-snapshot null; an inaccessible quota file degrades the same but leaves a trace. (Corrupt
    // CONTENT never reaches this catch: QuotaJson.decode collapses it to null itself.) Runs once,
    // at construction.
    private fun readFile(): QuotaSnapshot? =
        Cancellables.runCatchingCancellable { codec.decode(Files.readString(file)) }.getOrElse { failure ->
            val genuinelyAbsent = failure is java.nio.file.NoSuchFileException &&
                !Files.exists(file, java.nio.file.LinkOption.NOFOLLOW_LINKS)
            if (!genuinelyAbsent) {
                log(
                    "[quota] $file unreadable (${SafeFailureText.render(failure)}); " +
                        "no snapshot until the next round\n",
                )
            }
            null
        }
}

/** Construction-time hooks on a [QuotaTracker]: a credential reading listener and any record listeners. */
public data class QuotaHooks(
    public val credentialListener: CredentialQuotaListener? = null,
    public val onRecorded: Runnable? = null,
)
