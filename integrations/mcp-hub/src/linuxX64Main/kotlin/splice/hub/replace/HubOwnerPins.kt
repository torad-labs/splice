package splice.hub.replace

import splice.hub.handshake.HolderDrain
import splice.hub.handshake.Holders

private const val OWNER_PIN_BUSY = "the owner is already reconciling this drain"

/** A local pause becomes actionable only after the daemon excludes that exact generation from eviction. */
internal class HubOwnerPins(
    private val routes: Routes,
    private val holders: Holders,
    private val confirmed: () -> Unit,
) {
    private val active = HashMap<RouteKey, String>()
    private val pending = HashSet<RouteKey>()
    private val capture = HolderCandidateDetails()

    /** Targets with an owner call out, which look their route up again when it answers. */
    val asking: Set<RouteKey> get() = pending

    fun ready(drain: HolderDrain): Boolean = drain.ownerClaim?.let { active[drain.key()] == it } == true

    fun pause(route: Route, done: (String?) -> Unit) {
        val existing = holders.replacements.candidates.drain(route.server, route.launch)
        if (existing != null) return ensure(existing, done)
        val captured = capture.capture(route, holders.links.of(route))
        val drain = captured.first ?: return done(captured.second ?: "the retained holder cannot be drained")
        acquire(drain) { claim, failure ->
            if (claim == null) return@acquire done(failure)
            val refusal = retain(route, drain, claim)
            if (refusal != null) {
                routes.pins.release(drain, claim) {}
                done(refusal)
            } else {
                ensure(requireNotNull(holders.replacements.candidates.drain(route.server, route.launch)), done)
            }
        }
    }

    /** Saves the pause of [drain] under [claim], unless the route moved to another holder while the claim was asked
     *  for: that holder is not the one the claim keeps from eviction. */
    private fun retain(route: Route, drain: HolderDrain, claim: String): String? {
        val holder = holders.links.of(route)
        val (current, refusal) = capture.capture(route, holder)
        if (refusal != null) return refusal
        if (!matches(current, drain)) return "the retained generation changed before its pause"
        pending.add(drain.key())
        return holders.replacements.candidates.pause(route, holder, claim).also { pending.remove(drain.key()) }
    }

    private fun matches(retained: HolderDrain?, captured: HolderDrain): Boolean =
        retained != null && retained.socket == captured.socket && retained.generation == captured.generation

    fun maintain(drains: List<HolderDrain>) {
        val kept = drains.map(HolderDrain::key).toSet()
        active.keys.retainAll(kept)
        drains.forEach { drain ->
            when {
                drain.phase == ReplacementPhase.UNPINNING -> resume(drain) {}
                !ready(drain) -> ensure(drain) {}
            }
        }
    }

    fun resume(route: Route, done: (String?) -> Unit) {
        if (!pending.add(route.key())) return done(OWNER_PIN_BUSY)
        val drain = holders.replacements.candidates.beginResume(route)
        pending.remove(route.key())
        if (drain == null) done("this replacement cannot safely resume yet") else resume(drain, done)
    }

    private fun resume(drain: HolderDrain, done: (String?) -> Unit) {
        if (!pending.add(drain.key())) return done(OWNER_PIN_BUSY)
        val claim = drain.ownerClaim
        if (claim == null) {
            released(drain, null, done)
        } else {
            routes.pins.release(drain, claim) { failure -> released(drain, failure, done) }
        }
    }

    private fun released(drain: HolderDrain, failure: String?, done: (String?) -> Unit) {
        pending.remove(drain.key())
        if (failure != null) return done(failure)
        active.remove(drain.key())
        val route = routes.byKey(drain.key())
        val outcome = route?.let(holders.replacements.candidates::finishResume) ?: CheckpointOutcome.NOT_COMMITTED
        val message = when (outcome) {
            CheckpointOutcome.COMMITTED -> null
            CheckpointOutcome.NOT_COMMITTED ->
                "the owner released its pin but local drain removal could not be persisted"
            CheckpointOutcome.UNKNOWN -> "the owner released its pin and local drain removal outcome is unknown"
        }
        done(message)
    }

    private fun ensure(drain: HolderDrain, done: (String?) -> Unit) {
        if (ready(drain)) return done(null)
        if (!pending.add(drain.key())) return done(OWNER_PIN_BUSY)
        routes.pins.acquire(drain) { acquired, failure ->
            if (acquired == null) {
                pending.remove(drain.key())
                done(failure)
            } else {
                adopted(drain, acquired, done)
            }
        }
    }

    private fun adopted(drain: HolderDrain, claim: String, done: (String?) -> Unit) {
        val route = routes.byKey(drain.key())
        val adopted = route?.let { holders.replacements.candidates.adoptClaim(it, claim) }
        if (adopted == null) {
            pending.remove(drain.key())
            routes.pins.release(drain, claim) {}
            done("the owner claim could not be retained with the drain")
        } else {
            confirm(adopted, claim, done)
        }
    }

    private fun confirm(drain: HolderDrain, claim: String, done: (String?) -> Unit) {
        routes.pins.confirm(drain, claim) { failure ->
            pending.remove(drain.key())
            val retained = holders.replacements.candidates.drain(drain.server, drain.launch)
            val sameDrain = matches(retained, drain)
            val current = sameDrain && retained?.ownerClaim == claim && retained.phase != ReplacementPhase.UNPINNING
            if (failure == null && current) {
                active[drain.key()] = claim
                confirmed()
                done(null)
            } else {
                done(failure ?: "the drain changed while its owner claim was being confirmed")
            }
        }
    }

    private fun acquire(drain: HolderDrain, done: (String?, String?) -> Unit) {
        if (!pending.add(drain.key())) return done(null, OWNER_PIN_BUSY)
        routes.pins.acquire(drain) { claim, failure ->
            pending.remove(drain.key())
            done(claim, failure)
        }
    }
}
