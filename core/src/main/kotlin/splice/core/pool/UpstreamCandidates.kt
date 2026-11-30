package splice.core.pool

/** The checked-health observations that make particular member generations eligible for one request. */
public class UpstreamCandidates(private val epochs: Map<UpstreamIdentity, UpstreamReadyEpoch>) {
    /** Whether this observation named any candidates, regardless of whether their epochs are still current. */
    public val isEmpty: Boolean get() = epochs.isEmpty()

    internal fun allows(identity: UpstreamIdentity): Boolean = epochs[identity]?.let(identity::isReady) == true

    public fun stillAllows(lease: UpstreamLease): Boolean =
        epochs[lease.identity] === lease.readyEpoch && allows(lease.identity)
}

/** Reserving a place on an eligible server can fail for lack of health or lack of capacity. */
public sealed class UpstreamOffer {
    public data class Held(val lease: UpstreamLease) : UpstreamOffer()
    public data object Unavailable : UpstreamOffer()
    public data object Full : UpstreamOffer()
}
