// NEW: split from AccountPool — operator-facing views and next-target previews.
package splice.upstream.credentials

import splice.core.util.WallClock

internal fun interface PoolCandidateOrder {
    operator fun invoke(previousLabel: String?, pinLabel: String?, model: String?): List<PoolAccount>
}

internal data class PoolViewRequest(
    val sessionId: String?,
    val model: String?,
    val accounts: List<PoolAccount>,
    val byLabel: Map<String, PoolAccount>,
    val session: SessionAccount?,
    val pinLabel: String?,
    val lastSwitch: AccountSwitch?,
)

internal data class PoolNextTargetRequest(
    val sessionId: String?,
    val model: String?,
    val accounts: List<PoolAccount>,
    val byLabel: Map<String, PoolAccount>,
    val previous: SessionAccount?,
    val pinLabel: String?,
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

    fun nextTargetLabel(request: PoolNextTargetRequest, candidates: PoolCandidateOrder): String? {
        val at = now()
        val stay = CallerLogin(null, request.sessionId, request.accounts, request.model)
            .previewStay(request.previous, request.byLabel, request.pinLabel, at)
        val order = candidates(request.previous?.label, request.pinLabel, request.model)
        return AccountAvailability.upNext(order, at, stay, request.model).firstOrNull()?.label
    }
}
