package splice.modeshost

import splice.core.topology.TopologyFinding
import splice.modes.api.ModeCatalog
import splice.storage.config.StatePaths

/** Checks whether routes declared by modes in [catalog] collide with the daemon's own control routes. */
public fun interface RouteClaimsCheck {
    public fun of(catalog: ModeCatalog, paths: StatePaths): List<TopologyFinding>
}
