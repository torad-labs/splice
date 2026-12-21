package splice.desktop.testing

import splice.desktop.catalog.DoorCatalogMetadata
import splice.desktop.setup.DesktopManagedPolicy
import splice.desktop.setup.launcher.LauncherTemplates
import splice.models.catalog.CatalogMetadata
import java.nio.file.Path

/** The policy path is restored even if a daemon test fails or suspends during setup. */
object DesktopFixtures {
    val catalog: CatalogMetadata get() = DoorCatalogMetadata

    fun linuxDesktopEntry(spliceBin: Path): String = LauncherTemplates.linuxDesktopEntry(spliceBin)

    @PublishedApi
    internal var managed: Path?
        get() = DesktopManagedPolicy.redirected
        set(value) {
            DesktopManagedPolicy.redirected = value
        }

    inline fun <T> within(fixture: Path, block: () -> T): T {
        val previous = managed
        managed = fixture
        try {
            return block()
        } finally {
            managed = previous
        }
    }
}
