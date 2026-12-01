package splice.upstream.retry

import splice.core.failure.FailureCause
import splice.core.failure.Lift
import splice.core.failure.LiftSource
import splice.core.usage.PlanLimit
import splice.upstream.RetryNotice
import java.time.Instant

/** A retry hint without a quota window is a backoff, not evidence the provider will stay offline until then. */
internal object TransientRetryAfter {
    fun bounded(
        cause: FailureCause.Provider,
        plan: PlanLimit?,
        answeredAt: Instant,
        onRetry: RetryNotice,
    ): FailureCause.Provider = when {
        cause is FailureCause.Provider.Overloaded ->
            cause.copy(lift = boundedLift(cause.lift, answeredAt, onRetry))
        cause is FailureCause.Provider.Limited && cause.window == null && plan == null ->
            cause.copy(lift = boundedLift(cause.lift, answeredAt, onRetry))
        else -> cause
    }

    private fun boundedLift(lift: Lift, answeredAt: Instant, onRetry: RetryNotice): Lift {
        if (lift !is Lift.At || lift.source != LiftSource.RETRY_AFTER) return lift
        val latest = answeredAt.plusMillis(MAX_RATE_LIMIT_COOLDOWN_MS)
        if (lift.at <= latest) return lift
        onRetry("Transient Retry-After until ${lift.at} clamped to ${MAX_RATE_LIMIT_COOLDOWN_MS}ms")
        return lift.copy(at = latest)
    }
}
