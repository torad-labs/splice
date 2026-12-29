// NEW: outcome types and queue state transitions for ccd_session suggested tasks.
package splice.modes.ccdsession

import java.time.Instant

internal sealed class DismissOutcome {
    data object Withdrawn : DismissOutcome()
    data object AlreadyStarted : DismissOutcome()
    data object AlreadyDismissed : DismissOutcome()
    data object Expired : DismissOutcome()
    data object InFlight : DismissOutcome()
    data object NotFound : DismissOutcome()
}

internal sealed class ClaimOutcome {
    data class Claimed(val task: SuggestedTask) : ClaimOutcome()
    data object InFlight : ClaimOutcome()
    data object NotPending : ClaimOutcome()
    data object NotFound : ClaimOutcome()
}

internal sealed class ResolveOutcome {
    data class Resolved(val task: SuggestedTask) : ResolveOutcome()
    data object NotFound : ResolveOutcome()

    /** A `released` that names no claim, or one the task is no longer held under. */
    data object ClaimNotHeld : ResolveOutcome()
    data class BadRequest(val error: String) : ResolveOutcome()
}

internal data class SpawnResult(
    val task: SuggestedTask,
    val position: Int,
    val evicted: List<SuggestedTask>,
    val pending: List<SuggestedTask>,
)

internal class CcdTaskQueue {
    /** Apply the same dismissal on a lost claim as on a failed dispatch. Never stop a launched task. */
    fun releaseLapsed(bucket: SessionBucket, now: Instant) {
        val lapsed = bucket.active.filter { task ->
            task.claim?.at?.plusSeconds(CLAIM_LEASE_SECONDS)?.let { it <= now } == true
        }
        lapsed.forEach { resolveActive(bucket, bucket.active.indexOf(it), "released", null) }
    }

    /** Makes room for one more pending task, dismissing the oldest ones past the cap. A claimed task is never one. */
    fun evictIfFull(bucket: SessionBucket): List<SuggestedTask> {
        val pending = bucket.active.filter { it.state == TaskState.PENDING }
        val victims = pending.dropLast(MAX_PENDING_SUGGESTIONS - 1)
        bucket.active.removeAll(victims)
        return victims.map { it.copy(state = TaskState.DISMISSED) }.onEach { recordResolved(bucket, it) }
    }

    fun recordResolved(bucket: SessionBucket, task: SuggestedTask) {
        bucket.resolved.add(task)
        while (bucket.resolved.size > MAX_RESOLVED_TASKS) {
            bucket.resolved.removeAt(0)
        }
    }

    fun resolveActive(
        bucket: SessionBucket,
        activeIdx: Int,
        outcome: String,
        startedSessionId: String?,
    ): SuggestedTask? {
        val task = bucket.active[activeIdx]
        if (outcome == "withdraw" && task.claim != null) {
            val waiting = task.copy(claim = task.claim.copy(dismissOnRelease = true))
            bucket.active[activeIdx] = waiting
            return waiting
        }
        if (outcome == "released" && task.claim?.dismissOnRelease != true) {
            evictIfFull(bucket)
            val pending = task.copy(state = TaskState.PENDING, claim = null)
            bucket.active[bucket.active.indexOf(task)] = pending
            return pending
        }
        val nextState = resolvedState(outcome) ?: return null
        bucket.active.removeAt(activeIdx)
        val finished = task.copy(
            state = nextState,
            startedSessionId = if (nextState == TaskState.STARTED) startedSessionId else null,
            claim = null,
        )
        recordResolved(bucket, finished)
        return finished
    }

    private fun resolvedState(outcome: String): TaskState? = when (outcome) {
        "started" -> TaskState.STARTED
        "here" -> TaskState.HERE
        "dismissed", "withdraw", "released" -> TaskState.DISMISSED
        "expired" -> TaskState.EXPIRED
        else -> null
    }

    fun priorDismissOutcome(bucket: SessionBucket, taskId: String): DismissOutcome {
        val prior = bucket.resolved.lastOrNull { it.taskId == taskId }
        return when (prior?.state) {
            TaskState.STARTED, TaskState.HERE -> DismissOutcome.AlreadyStarted
            TaskState.DISMISSED -> DismissOutcome.AlreadyDismissed
            TaskState.EXPIRED -> DismissOutcome.Expired
            TaskState.PENDING, TaskState.IN_FLIGHT, null -> DismissOutcome.NotFound
        }
    }
}
