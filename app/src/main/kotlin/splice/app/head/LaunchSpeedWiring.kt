// NEW: gpt-speed (docs/specs/gpt-speed.md, decisions 1 and 3) — what the launch service offers as /fast and /ultrafast
// and what the speed hook sets, wired from the daemon's one record of each session's speed and each head's catalog.
// Its own file so ControlPlane hands it on in one line (concentration).
package splice.app.head

import splice.app.control.ManagedHead
import splice.app.provider.ServingProviders
import splice.core.model.HeadDiscoveredModels
import splice.core.speed.SpeedCatalog
import splice.core.topology.AuthKind
import splice.launch.LaunchModelSelection
import splice.launch.recipe.DoorSpeedTarget
import splice.launch.recipe.DoorSpeedTargets
import splice.launch.recipe.LaunchSpeeds
import splice.storage.speed.SessionSpeeds

internal class LaunchSpeedWiring(private val sessions: SessionSpeeds, rosters: HeadDiscoveredModels) {
    private val catalog = SpeedCatalog(rosters)

    /** The speeds over [heads] and the door's ChatGPT providers ([doorProviders]): a head signed in with ChatGPT
     *  offers its pinned model's tiers; any other, none. */
    fun of(heads: Map<String, ManagedHead>, doorProviders: ServingProviders? = null): LaunchSpeeds = LaunchSpeeds(
        sessions,
        catalog,
        chatGpt = { key ->
            val head = heads[key]?.takeIf { it.authSurface.authKind == AuthKind.ChatgptOAuth.wire }
            val boot = head?.launchSpec?.models?.pinnedModel
            boot?.let { LaunchModelSelection.pinned(it, head.statusline.catalog?.live()) }
        },
        door = DoorSpeedTargets {
            doorProviders?.invoke().orEmpty()
                .filter { it.authKind == AuthKind.ChatgptOAuth.wire }
                .mapNotNull { provider ->
                    provider.pinnedModel?.takeIf(String::isNotBlank)?.let { DoorSpeedTarget(provider.booksKey, it) }
                }
        },
    )
}
