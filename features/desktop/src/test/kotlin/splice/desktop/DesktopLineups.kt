// Lineups the desktop tests stand on: providers with their models, and the catalog the daemon publishes for them.
package splice.desktop

import kotlinx.coroutines.Dispatchers.Unconfined
import kotlinx.coroutines.runBlocking
import splice.desktop.catalog.CatalogFile
import splice.desktop.catalog.DesktopLineup
import splice.desktop.catalog.DoorModel
import splice.desktop.catalog.PublishedCatalog
import splice.desktop.catalog.SelectorAliases
import java.nio.file.Path

internal fun lineupOf(vararg providers: Pair<DoorProvider, List<DoorModel>>): DesktopLineup =
    DesktopLineup(
        providers.map { it.first },
        providers.flatMap { it.second },
        emptyList(),
        SelectorAliases(providers.map { it.first.key }),
    )

/** This lineup with the catalog its providers publish under [tmp], as the daemon publishes it. */
internal fun DesktopLineup.catalogued(tmp: Path): DesktopLineup {
    val published = PublishedCatalog(CatalogFile(tmp.resolve("model-catalog.json"), {}), Unconfined)
    runBlocking { published.publish(this@catalogued) }
    return copy(catalog = published.current)
}
