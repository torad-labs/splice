// NEW: split from AccountPool — the head's last-switch and last-served-login tracking.
package splice.upstream.credentials

import java.util.concurrent.atomic.AtomicReference

internal fun interface AccountSwitchBuild {
    operator fun invoke(from: String, to: String): AccountSwitch?
}

internal class HeadSwitchTracker {
    private val headLastSwitch = AtomicReference<AccountSwitch?>(null)

    // The login the head last served a new or moved session on: a change of it is the head's switch, once per change.
    private val headServing = AtomicReference<String?>(null)

    val last: AccountSwitch? get() = headLastSwitch.get()

    fun clear() {
        headLastSwitch.set(null)
        headServing.set(null)
    }

    /** Records a head switch when the served login changes and [leads] says this turn is the command's own model. */
    fun track(
        chosenLabel: String,
        previous: SessionAccount?,
        moved: AccountSwitch?,
        leads: Boolean,
        build: AccountSwitchBuild,
    ): AccountSwitch? {
        val turned = if (previous == null || moved != null) headServing.takeIf { leads } else null
        val from = turned?.getAndSet(chosenLabel)
        val switch = from?.takeIf { it != chosenLabel }?.let { build(it, chosenLabel) }
        switch?.let(headLastSwitch::set)
        return switch
    }
}
