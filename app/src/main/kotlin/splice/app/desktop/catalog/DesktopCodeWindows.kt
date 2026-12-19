package splice.app.desktop.catalog

import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonObject
import splice.storage.io.SecureFile
import java.nio.file.Path

/** Native Code settings for every selectable model, not just the first model of a session. */
internal class DesktopCodeWindows(state: Path) {
    val file: Path = state.resolve("desktop-code-windows.json")

    fun publish(catalog: DoorCatalog) {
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

// Claude Code rejects smaller values for autoCompactWindow. Never round a serving ceiling up.
private const val MINIMUM_CODE_WINDOW = 100_000L
