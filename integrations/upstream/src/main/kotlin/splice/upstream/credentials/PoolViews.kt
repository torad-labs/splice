// NEW: split from AccountPool — operator-facing views and next-target previews.
package splice.upstream.credentials

import splice.core.util.WallClock

internal fun interface PoolCandidateOrder {
    operator fun invoke(previousLabel: String?, pinLabel: String?, model: String?): List<PoolAccount>
}

/** What a view or a next-target preview is asked about: one session, or the head when [sessionId] is null. */
internal data class PoolViewRequest(
    val sessionId: String?,
    val model: String?,
    val accounts: List<PoolAccount>,
    val byLabel: Map<String, PoolAccount>,
    val session: SessionAccount?,
    val pinLabel: String?,
    /** The head's own last switch, which only a view of the head shows; null where none is shown. */
    val lastSwitch: AccountSwitch?,
)

internal class PoolViews(private val now: WallClock) {
    fun view(request: PoolViewRequest, candidates: PoolCandidateOrder): AccountPoolView {
        val at = now()
        val session = request.session
        val stay = CallerLogin(null, request.sessionId, request.accounts, request.model)
            .previewStay(session, request.byLabel, request.pinLabel, at)
        return AccountPoolView(
            selectedLabel = session?.label?.takeIf(request.byLabel::containsKey),
            accounts = request.accounts.map { account -> AccountViewing(at, request.model)(account, session?.label) },
            lastSwitch = if (request.sessionId == null) request.lastSwitch else session?.lastSwitch,
            blockedUntilEpochSecondsByLabel = request.accounts.mapNotNull { account ->
                AccountAvailability.blockedUntil(account, at, request.model)?.let { account.label to it }
            }.toMap(),
            followingLabel = AccountAvailability.upNext(
                candidates(session?.label, request.pinLabel, request.model),
                at,
                stay,
                request.model,
            ).getOrNull(1)?.label,
        )
    }

    fun nextTargetLabel(request: PoolViewRequest, candidates: PoolCandidateOrder): String? {
        val at = now()
        val stay = CallerLogin(null, request.sessionId, request.accounts, request.model)
            .previewStay(request.session, request.byLabel, request.pinLabel, at)
        val order = candidates(request.session?.label, request.pinLabel, request.model)
        return AccountAvailability.upNext(order, at, stay, request.model).firstOrNull()?.label
    }
}
