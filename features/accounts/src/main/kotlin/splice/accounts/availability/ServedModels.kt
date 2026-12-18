// NEW (Dec 17, 2026): a provider counts as available only when it serves a model a turn can reach.
//
// Kimi read AVAILABLE with "-" for its models on Dec 17, 2026: its login was open, but the gateway's model setting
// served none of the six models its API listed, so no turn could reach it. An open login says nothing about that.
package splice.accounts.availability

/** What a provider's model list leaves it to serve: [listed] models its provider lists, [setToNone] when the gateway's
 *  model setting for it serves none of them. */
public data class ModelRoster(val listed: Int, val setToNone: Boolean)

/** Holds a provider whose login is open but which serves no model, and says why. */
public class ServedModels {
    /** [provider] as its [roster] leaves it: one that would read available with no ready model reads NO MODELS. */
    public fun apply(provider: ProviderAvailability, roster: ModelRoster): ProviderAvailability =
        if (!provider.status.usable || provider.models.readyModels.isNotEmpty()) {
            provider
        } else {
            provider.copy(status = AvailabilityStatus.NO_MODELS, earliestResetEpochSeconds = null, reason = why(roster))
        }

    private fun none(roster: ModelRoster): String = "serves none of its ${roster.listed} listed models"

    private fun why(roster: ModelRoster): String = when {
        roster.listed == 0 -> "serves no model: its provider listed none"
        roster.setToNone -> "${none(roster)}: the Console's Gateway page has it set to none"
        else -> "${none(roster)}: the Console's Gateway page has them all turned off"
    }
}
