// NEW: split from AccountPool — candidate ordering and admission choice.
package splice.upstream.credentials

import splice.core.util.WallClock
import java.util.concurrent.atomic.AtomicReference

internal data class ChosenAccount(
    val account: PoolAccount,
    val lease: Lease,
)

internal class PoolAdmission(
    private val now: WallClock,
    private val pins: PinBook,
    private val orderedLabels: AtomicReference<List<String>>,
) {
    /** One order for selection and its preview. */
    fun candidates(
        previousLabel: String?,
        current: AccountMembership,
        pinLabel: String?,
        model: String? = null,
    ): List<PoolAccount> {
        val byLabel = current.byLabel
        val primary = current.primary
        val pin = pinLabel?.let(byLabel::get)
        val previous = previousLabel?.let(byLabel::get)
        val byReset = current.accounts.sortedWith(AccountAvailability.resetOrder(now(), model))
        val ordered = orderedLabels.get().mapNotNull(byLabel::get)
        val policy = if (ordered.isEmpty()) {
            listOfNotNull(previous) + byReset
        } else {
            listOfNotNull(previous) + ordered + listOfNotNull(primary) + byReset
        }
        return (listOfNotNull(pin) + policy).distinctBy { it.label }
    }

    /** The first free login in [candidates] order; when none is free, the credential-selectable login whose hold resets first. */
    fun choose(
        previous: SessionAccount?,
        at: Long,
        excluded: Set<String>,
        current: AccountMembership,
        caller: CallerLogin,
    ): ChosenAccount? {
        val pinLabel = pins.forSession(caller.session)
        val preference = listOfNotNull(
            pinLabel?.let(current.byLabel::get),
            caller.preferred(previous)?.let(current.byLabel::get),
        )
        val order = (preference + candidates(caller.continuesFrom(previous), current, pinLabel, caller.model))
            .distinctBy(PoolAccount::label)
            .filter { it.label !in excluded && it.label !in caller.never }
        val stay = caller.stays(previous, current.byLabel, preference, at)?.takeIf { it.label !in excluded }
        val free = AccountAvailability.preferredFree(order, at, caller.model)
        val held = AccountAvailability.nearestHeld(order, at, caller.model)
        val eligible = listOfNotNull(stay.takeIf { free.isNotEmpty() }) + when {
            excluded.isNotEmpty() -> free
            else -> free.ifEmpty { held }
        }
        val lastResort = OwnerBlocks.lastResort(order, at).takeIf { excluded.isEmpty() }.orEmpty()
        return (eligible + lastResort).distinctBy(PoolAccount::label).firstNotNullOfOrNull { account ->
            account.acquireCredential(at, now)?.let { lease -> ChosenAccount(account, lease) }
        }
    }
}
