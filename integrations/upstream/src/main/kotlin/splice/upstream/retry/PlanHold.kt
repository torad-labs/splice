// NEW: V4-233's plan hold. When Anthropic's unified family names a PLAN window spent (status
// rejected, a five_hour or seven_day claim, and the plain reset), a re-send before that reset cannot
// succeed, so the head hands its clients the reset instead of the cooldown's 120s lift, and a
// persistent client sleeps once, until the plan comes back.
//
// It sits beside RateLimitCooldown, which owns one and clears it on restart, rather than inside it,
// because that class is at detekt's function ceiling. It holds no turn: each turn asks the provider
// itself, so the next one notices a top-up. What this adds is only the deadline the
// CLIENT is told and the window status reads.
//
// Nov 3, 2026: a window of one model's week holds the login for that model alone (PlanLimit.oneModel), beside the one
// window of the whole login, each until its own reset; an answer for a model ends the whole login's hold and that
// model's, never another model's.
//
// Nov 12, 2026: a hold also ends when the provider's own usage reading shows its window was reset before its time
// ([PlanHold.weigh]). Until then only an answered turn ended one sooner, and no turn is sent to a held login while
// another is open, so a login a person reset at the provider stayed out of the pool until the reset its refusal had
// named. That morning one login read 0% of its Fable week after such a reset, and the pool would have passed it over
// until the next Wednesday while the last open login ran out (he has many resets in hand and wants to hear when the
// pool is on its last account close to a limit, so he can call a reset).
//
// Nov 13, 2026: the figure each held window last read is kept beside its hold, where a restart finds it. The figures
// lived in memory alone, so a restart, and a login stood up again after its credential changed, brought the hold back
// without them. A login whose week had been reset by then read 0% from its first reading on, which is no fall from
// 0%, and it stayed held for the five days its refusal had named.
package splice.upstream.retry

import splice.core.usage.FIVE_HOUR_CLAIM
import splice.core.usage.ModelQuota
import splice.core.usage.PlanLimit
import splice.core.usage.QuotaSnapshot
import splice.core.usage.SEVEN_DAY_CLAIM
import splice.core.util.ElapsedClock
import splice.core.util.WallClock
import splice.upstream.RetryNotice
import splice.upstream.StreamStart
import java.time.Instant
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicReference

/** [clock] is the owning cooldown's ElapsedClock, so the hold and the horizon share one base;
 *  [wallClock] converts the upstream's absolute reset into a delay on it, as captureProviderReset
 *  does, because the two bases must never mix. */
public class PlanHold internal constructor(
    private val clock: ElapsedClock,
    private val wallClock: WallClock,
    /** V4-412: where the hold is kept between restarts; the default remembers nothing on disk. */
    private val holds: ProviderHolds = ProviderHolds(null),
    /** What an answer on this login does to everything its refusal left standing ([RateLimitCooldown.acceptance]):
     *  the whole login's window reading reset before its time does the same. */
    private val opened: StreamStart = StreamStart { },
) {
    /** Each window's figure as last read: a model's week under the provider's name for it, the login's own five hours
     *  and week under their claims. Kept whether or not a hold is live, since the figure a reset falls from is most
     *  often read before the refusal that holds the login. The figures of the held windows are written beside the
     *  holds ([figures]) and come back with them ([recall]): a hold that comes back without its figure cannot tell a
     *  window reset in between from one it has never read. */
    private val read = ConcurrentHashMap<String, Double>()

    /** The held windows by the model each holds the login for, the whole login's under null. */
    private val held = AtomicReference<Map<String?, Held>>(emptyMap())

    /** Records [limit] and returns the delay until its reset, or null when that reset has already
     *  passed, or when it is one model's week and names no model, which holds nothing: splice cannot tell which
     *  turns it refuses. For each model, and for the whole login, the later reset wins, as on every horizon in
     *  RateLimitCooldown. */
    public fun hold(limit: PlanLimit, onRetry: RetryNotice): Long? {
        val delayMs = limit.resetEpochSeconds * MS_PER_S - wallClock()
        if (delayMs <= 0L || limit.modelUnknown) return null
        val candidate = Held(clock() + delayMs, limit)
        holds.refusing {
            val kept = held.updateAndGet { current ->
                val prior = current[limit.model]
                val later = prior == null || candidate.untilMs > prior.untilMs
                if (later) current + (limit.model to candidate) else current
            }
            write(kept)
        }
        val held = limit.model?.let { " for $it" }.orEmpty()
        onRetry(
            "429 plan limit: the upstream names its ${limit.claim} window spent$held until " +
                "${Instant.ofEpochSecond(limit.resetEpochSeconds)}; clients are told to come back then",
        )
        return delayMs
    }

    /** How long the whole login's held window stays spent; 0 when no such hold is live. */
    public fun forMs(): Long = held.get()[null]?.let { maxOf(0L, it.untilMs - clock()) } ?: 0L

    /** The whole login's held window, exactly as the upstream named it, while the hold is live; null otherwise. */
    public fun live(): PlanLimit? = held.get()[null]?.takeIf { it.untilMs > clock() }?.limit

    /** The held window that refuses a turn of [model]: the whole login's, else that model's week; null when neither
     *  is live. A null [model] meets the whole login's alone. */
    public fun live(model: String?): PlanLimit? =
        live() ?: model?.let { held.get()[it] }?.takeIf { it.untilMs > clock() }?.limit

    /** Each live week of one model, as the upstream named it, the soonest reset first. */
    public fun models(): List<PlanLimit> = held.get().entries
        .filter { (model, hold) -> model != null && hold.untilMs > clock() }
        .map { it.value.limit }
        .sortedBy(PlanLimit::resetEpochSeconds)

    /** An answered turn of [model] ends the whole login's hold and that model's: the window is open again (a top-up,
     *  or a reset that came early). Another model's week stays held: an Opus answer says nothing of Fable's week. A
     *  restart does not (V4-412): the upstream's statement outlives the process, and the first turn after it asks the
     *  provider anyway. */
    internal fun clear(model: String? = null) {
        write(held.updateAndGet { current -> current - setOf(null, model) })
    }

    /** Weighs a usage reading of this login and ends each hold whose window reads lower than it last did and below
     *  full: one model's week alone, the whole login's as an answer would. Returns what ended, a model's id or the
     *  login's own window in words (`7-day`), none when no hold did.
     *
     *  What ends a hold is a figure that FELL, never a figure below full. A reading taken off an answer's headers
     *  carries the model weeks of an older one (QuotaSnapshot.keepingModelsOf), so a week read at 99% five minutes
     *  before its refusal reads 99% after it too, and says nothing. Usage inside a window only falls when the window
     *  was reset. A window that rolls over at its own time falls too, and by then its hold has run out by itself.
     *
     *  One reading is weighed whole under the monitor refusals are written under ([ProviderHolds.refusing]): a refusal
     *  lands before it, and is weighed and written with the rest, or after it, and is neither ended by the answer this
     *  reading stands for nor left out of the file by the holds this reading had seen. */
    internal fun weigh(reading: QuotaSnapshot): List<String> = synchronized(holds) {
        val weeks = reading.models.filter { fell(it.model, it.usedPercent) && !it.usedUp }
        val own = listOf(FIVE_HOUR_CLAIM to reading.fiveHour, SEVEN_DAY_CLAIM to reading.sevenDay)
            .filter { (claim, window) -> window != null && fell(claim, window.usedPercent) && !window.usedUp }
            .map { it.first }
        val models = models().mapNotNull { it.model }.filter { model -> weeks.any { it.weekOf(model) } }
        val kept = held.updateAndGet { current -> current - models.toSet() }
        // Written when no hold ended too: a window still held keeps the figure this reading gave it. The same holds
        // with the same figures are not written again (ProviderHolds.plans).
        if (models.isNotEmpty() || kept.isNotEmpty()) write(kept)
        val login = live()?.takeIf { it.claim in own }
        if (login != null) opened()
        models + listOfNotNull(login?.windowWords)
    }

    /** Whether [window] reads lower than it last did. Its figure is kept either way. */
    private fun fell(window: String, percent: Double): Boolean = read.put(window, percent)?.let { percent < it } == true

    /** V4-412: brings back a hold a restart interrupted, silently and without writing it again;
     *  a reset that has already passed restores nothing, and neither does one model's week that names no model. */
    internal fun restore(limit: PlanLimit) {
        val delayMs = limit.resetEpochSeconds * MS_PER_S - wallClock()
        if (delayMs > 0L && !limit.modelUnknown) {
            held.updateAndGet { it + (limit.model to Held(clock() + delayMs, limit)) }
        }
    }

    /** Brings back the figures a restart kept beside its holds. One read since then stands. */
    internal fun recall(figures: Map<String, Double>) {
        figures.forEach { (window, percent) -> read.putIfAbsent(window, percent) }
    }

    private fun write(kept: Map<String?, Held>) {
        holds.plans(kept[null]?.limit, kept.filterKeys { it != null }.values.map(Held::limit), figures(kept))
    }

    /** What [read] holds of the windows [kept] holds: the figure each hold falls from, written beside it. */
    private fun figures(kept: Map<String?, Held>): Map<String, Double> {
        val claim = kept[null]?.limit?.claim
        val models = kept.keys.filterNotNull()
        return read.filter { (window, percent) ->
            window == claim || models.any(ModelQuota(window, percent)::weekOf)
        }
    }
}

private data class Held(val untilMs: Long, val limit: PlanLimit)
