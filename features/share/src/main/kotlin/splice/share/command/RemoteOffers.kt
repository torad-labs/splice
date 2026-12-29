// What a machine's `GET /` offers for a command's own address: `splice remote add` checks an address against it, and
// the bare `splice remote` says from it whether a kept address still has what it asks for.
package splice.share.command

import splice.core.server.ShareInfo
import splice.core.server.ShareOffer
import splice.core.topology.RemoteAddress

internal class RemoteOffers {
    /** The command [info] offers as [head]: by its own name first, else by the head behind it. */
    fun named(info: ShareInfo, head: String): ShareOffer? =
        info.commands.firstOrNull { it.command == head } ?: info.commands.firstOrNull { it.head == head }

    /** What [offer] on [machine] lacks that [address] asks for: the login `auth=` names, or a model `models=` lists. */
    fun lacking(machine: String, offer: ShareOffer, address: RemoteAddress): String? {
        val login = address.auth?.takeIf { it !in offer.logins }
        val model = address.models.firstOrNull { it !in offer.models }
        val logins = offer.logins.joinToString(", ").ifEmpty { "one, which an address can't name" }
        return when {
            login != null -> "${offer.command} on $machine has no login named '$login'; it has $logins"
            model != null ->
                "${offer.command} on $machine has no model named '$model'; it has ${offer.models.joinToString(", ")}"
            else -> null
        }
    }
}
