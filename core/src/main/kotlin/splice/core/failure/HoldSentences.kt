// NEW: failure-handling slice 5 (2026-10-27). The sentences of a turn that holds for its cause to lift, and of a hold
// that ends without the turn going on (final-design.md section 10, the Limited, NeedsPayment and HoldOutlasted rows).
// A hold's line says what the turn met and when it continues; an outlasted hold's line says why it stopped in the
// held cause's own words, so a held limit, a held overload and a held spent account each read as themselves.
package splice.core.failure

import java.time.Duration
import java.time.Instant
import java.util.concurrent.TimeUnit

/** The longest wait a line says as a stretch ("in 5 minutes"); a later one is said as a clock time. */
private val SAID_AS_A_STRETCH: Duration = Duration.ofHours(1)

/** What a hold line says next, by how it ends. */
private const val CONTINUES_AS_IT_LIFTS = "This turn waits and continues as soon as it lifts."

/** What a payment hold line says the person does, and that the turn goes on once they have. */
private const val CONTINUES_BY_ITSELF = " and this turn continues by itself."

/** What an ended payment line says the person does after settling it. */
internal const val THEN_SEND_AGAIN = ", then send the message again."

/** What a no-hold ending says next: the request opted out of waiting for limits to lift. */
private const val NO_HOLD_NEXT = "Waiting for limits is disabled for this request."

/** The sentences of a held turn and of an outlasted hold. */
internal class HoldSentences(private val spoken: Spoken) {
    /** The line that opens a hold: what [cause] is, and when the turn goes on. */
    fun holding(cause: FailureCause, hold: Recovery.Hold, facts: LineFacts): Said =
        if (cause is FailureCause.Provider.Limited) {
            limit(cause, hold, facts)
        } else if (cause is FailureCause.Provider.NeedsPayment) {
            credit(cause, facts, CONTINUES_BY_ITSELF)
        } else {
            Said("${facts.head} is overloaded", next = Next.Then(until(hold, facts.now)))
        }

    /** A limit held: until its stated reset, softly where a probe may find it lifted sooner, or until it lifts. */
    private fun limit(cause: FailureCause.Provider.Limited, hold: Recovery.Hold, facts: LineFacts): Said {
        val head = facts.head
        val window = spoken.window(cause.window)
        val reached = if (window == null) "$head is at its usage limit" else "$head reached $window"
        val at = hold.until ?: return Said(
            "$head reached ${window ?: "its usage limit"} without saying when it resets",
            next = Next.Then(CONTINUES_AS_IT_LIFTS),
        )
        return when {
            facts.request.otherLogin -> everyLogin(head, at)
            !hold.soft -> Said(reached, next = Next.Then(until(hold, facts.now)))
            else -> Said(
                if (window == null) "$reached until ${spoken.at(at)}" else "$reached, which resets ${spoken.at(at)}",
                next = Next.Then("This turn waits and continues then, or sooner if the limit lifts."),
            )
        }
    }

    /** A limit held on a command with more than one login. A turn is held there only once no login can serve it (a
     *  free one takes it instead), so the line says that, and not one login's window: on Nov 12, 2026 eleven sessions
     *  waited three hours on a model every login had spent, each told only that the command "reached its weekly
     *  limit" while most logins' weeks read half used. */
    private fun everyLogin(head: String, at: Instant): Said = Said(
        "Every $head login is at its usage limit for this model, the first until ${spoken.at(at)}",
        next = Next.Then("This turn waits and continues then, or as soon as a login frees or one is added."),
    )

    /** A spent account or an inactive subscription, which the person settles with the provider they pay. */
    fun credit(cause: FailureCause.Provider.NeedsPayment, facts: LineFacts, then: String): Said {
        val whose = facts.providerName?.let { "${facts.head}'s $it" } ?: "${facts.head}'s"
        val with = facts.providerName?.let { " with $it" }.orEmpty()
        return if (cause.subscription) {
            Said("$whose subscription is not active", next = Next.Then("Renew it$with$then"))
        } else {
            Said("$whose account cannot pay for this turn", cause.said, Next.Then("Add credit$with$then"))
        }
    }

    /** When a held turn continues: in a stretch it can say, or at the clock time it waits for. */
    private fun until(hold: Recovery.Hold, now: Instant): String {
        if (hold.soft) return CONTINUES_AS_IT_LIFTS
        val at = hold.until ?: return CONTINUES_AS_IT_LIFTS
        val left = Duration.between(now, at)
        return if (left < SAID_AS_A_STRETCH) {
            "This turn continues in ${spoken.span(left.toMillis().coerceAtLeast(0L))}."
        } else {
            "This turn waits until ${spoken.at(at)} and continues then."
        }
    }

    /** A hold that ended without the turn going on, in its held cause's words. */
    fun outlasted(cause: FailureCause.Splice.HoldOutlasted, facts: LineFacts): Said = when (cause.why) {
        Outlast.WALL -> handedOver(cause, facts)
        Outlast.TOO_FAR -> tooFar(cause, facts)
        Outlast.MISSED_RESETS -> missed(cause, facts)
        Outlast.MAX_HOLD -> week(cause, facts)
        Outlast.MOVES -> moves(cause, facts)
        Outlast.NO_HOLD -> noHold(cause, facts)
    }

    /** The caller opted out of holds: state the limit, payment or overload clearly and stop without waiting. */
    private fun noHold(cause: FailureCause.Splice.HoldOutlasted, facts: LineFacts): Said {
        val head = facts.head
        val held = cause.held
        val at = cause.nextReset?.let(spoken::at)
        val what = when {
            held is FailureCause.Provider.NeedsPayment -> return credit(held, facts, THEN_SEND_AGAIN)
            held !is FailureCause.Provider.Limited -> "$head is overloaded until ${at ?: "later"}"
            at == null ->
                "$head reached ${spoken.window(held.window) ?: "its usage limit"} without saying when it resets"
            else -> limitUntil(head, spoken.window(held.window), at, facts.request.otherLogin)
        }
        return Said(what, next = Next.Then(NO_HOLD_NEXT))
    }

    /** No login can serve the turn's model while another model has room (Nov 17, 2026): the turn's re-send goes on
     *  under that model, so nothing waits. */
    private fun moves(cause: FailureCause.Splice.HoldOutlasted, facts: LineFacts): Said {
        val window = (cause.held as? FailureCause.Provider.Limited)?.window?.let(spoken::window)
        val what = window?.let { "Every ${facts.head} login reached $it" }
            ?: "No ${facts.head} login can serve this model"
        return Said(
            what,
            next = Next.Resend(SEND_LATER, onResend = ", so this turn goes on under a model that has room"),
        )
    }

    /** A limit the session cannot wait out, told to Claude Code with its reset (family L): one login names the reset
     *  it retries at, a pool the 30 s in which it checks every login again. */
    private fun handedOver(cause: FailureCause.Splice.HoldOutlasted, facts: LineFacts): Said {
        val reset = cause.nextReset
        if (reset == null && cause.held.resumeAt != null) {
            return Said("${facts.head} asked this turn to retry later", next = Next.Resend(SEND_LATER))
        }
        if (reset == null) {
            val held = cause.held
            return if (held is FailureCause.Provider.NeedsPayment) {
                credit(held, facts, CONTINUES_BY_ITSELF).copy(next = Next.Resend(SEND_LATER))
            } else {
                Said(
                    "${facts.head} reached its usage limit without saying when it resets",
                    next = Next.Resend(SEND_LATER),
                )
            }
        }
        val window = (cause.held as? FailureCause.Provider.Limited)?.window?.let(spoken::window)
        val what = limitUntil(facts.head, window, spoken.at(reset), facts.request.otherLogin)
        val next = if (facts.request.otherLogin) {
            "Claude Code checks again in ${spoken.span(TimeUnit.SECONDS.toMillis(RECHECK_SECONDS))} " +
                "and continues on the first login that frees."
        } else {
            "Claude Code retries at that time."
        }
        return Said(what, next = Next.Then(next))
    }

    private fun limitUntil(head: String, window: String?, at: String, otherLogin: Boolean): String = when {
        otherLogin && window == null -> "Every $head login is at its usage limit, the first until $at"
        otherLogin -> "Every $head login is at its usage limit; the first reached $window, until $at"
        window == null -> "$head is at its usage limit until $at"
        else -> "$head reached $window, which resets $at"
    }

    /** A reset past the seven days a turn may hold. */
    private fun tooFar(cause: FailureCause.Splice.HoldOutlasted, facts: LineFacts): Said {
        val head = facts.head
        val at = cause.nextReset?.let(spoken::at)
        val held = cause.held
        return if (held is FailureCause.Provider.Limited) {
            val window = spoken.window(held.window) ?: "its usage limit"
            Said(
                "$head reached $window, which resets ${at ?: "later"}",
                next = Next.Then("That is longer than a turn can wait, so send the message again then."),
            )
        } else if (held is FailureCause.Provider.NeedsPayment) {
            credit(held, facts, THEN_SEND_AGAIN)
        } else {
            Said("$head is overloaded until ${at ?: "later"}", next = Next.Resend(SEND_AFTER))
        }
    }

    /** A cause that did not lift at three times it stated. */
    private fun missed(cause: FailureCause.Splice.HoldOutlasted, facts: LineFacts): Said {
        val head = facts.head
        val next = cause.nextReset?.let { Next.Then("Its next stated reset is ${spoken.at(it)}.") } ?: Next.None
        val held = cause.held
        return if (held is FailureCause.Provider.Limited) {
            Said("$head's usage limit did not lift at the times it stated, so this turn stopped", next = next)
        } else if (held is FailureCause.Provider.NeedsPayment) {
            stillCannotPay(held, facts, "at the times it stated")
        } else {
            Said("$head stayed overloaded past the times it stated", next = Next.Resend(SEND_LATER))
        }
    }

    /** A hold that reached its seven days. */
    private fun week(cause: FailureCause.Splice.HoldOutlasted, facts: LineFacts): Said {
        val head = facts.head
        val held = cause.held
        return if (held is FailureCause.Provider.Limited) {
            Said("$head is still at its usage limit after 7 days, so this turn stopped")
        } else if (held is FailureCause.Provider.NeedsPayment) {
            stillCannotPay(held, facts, "after 7 days")
        } else {
            Said("$head stayed overloaded for 7 days", next = Next.Resend(SEND_LATER))
        }
    }

    private fun stillCannotPay(held: FailureCause.Provider.NeedsPayment, facts: LineFacts, how: String): Said {
        val whose = facts.providerName?.let { "${facts.head}'s $it" } ?: "${facts.head}'s"
        val with = facts.providerName?.let { " with $it" }.orEmpty()
        return if (held.subscription) {
            Said(
                "$whose subscription is still not active $how, so this turn stopped",
                next = Next.Then("Renew it$with, then send the message again."),
            )
        } else {
            Said(
                "$whose account still cannot pay $how, so this turn stopped",
                next = Next.Then("Add credit$with, then send the message again."),
            )
        }
    }
}
