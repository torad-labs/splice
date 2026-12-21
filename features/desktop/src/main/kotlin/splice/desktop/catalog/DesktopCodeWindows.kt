package splice.desktop.catalog

import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonObject
import splice.head.MINIMUM_CODE_WINDOW
import splice.storage.io.SecureFile
import java.nio.file.Path

/** Native Code settings for every selectable model, not just the first model of a session. */
public class DesktopCodeWindows(state: Path) {
    public val file: Path = state.resolve("desktop-code-windows.json")

    public fun publish(catalog: DoorCatalog) {
        val settings = buildJsonObject {
            putJsonObject("modelSettings") {
                for (model in catalog.desktop) {
                    val window = model.fact.contextWindow
                    if (window >= MINIMUM_CODE_WINDOW) {
                        putJsonObject(model.desktopId) { put("autoCompactWindow", window) }
                    }
                }
            }
        }
        SecureFile.writeAtomic0600(file, settings.toString() + "\n")
    }
}
