// Retires legacy non-UUID config ids (`splice-side-by-side` or invalid primary ids) and clears stale `hybridPointer`
// entries in Claude Desktop `_meta.json` files. Claude Desktop only reads 36-character lowercase UUID config ids
// (`DesktopConfigId.valid`) and prefers `hybridPointer` over `appliedId`, so leaving either behind sends Desktop
// straight to a claude.ai or hybrid sign-in instead of Splice's door.
package splice.app.desktop.setup

import kotlinx.serialization.json.JsonObject
import splice.client.desktop.DesktopAppConfig
import splice.client.desktop.HYBRID_POINTER_KEY
import java.nio.file.Files
import java.nio.file.Path

internal class LegacyBesideRepair(private val files: DesktopLibraryFiles = DesktopLibraryFiles()) {
    /** Removes `splice-side-by-side.json` and its `_meta.json` entry from [config], returning true if anything was
     *  present. */
    fun retire(config: DesktopAppConfig): Boolean = retireId(config, LEGACY_SIDE_BY_SIDE_ID)

    /** Removes [id] (its `.json` file and `_meta.json` entry) from [config], returning true if anything was present. */
    fun retireId(config: DesktopAppConfig, id: String): Boolean {
        val removedFile = Files.deleteIfExists(config.file(id))
        val meta = files.read(config.meta) ?: return removedFile
        val without = config.withoutSplice(meta, id, previous = null)
        if (without == meta) return removedFile
        if (config.empty(without)) Files.deleteIfExists(config.meta) else files.write(config.meta, without)
        return true
    }

    /** Whether [after] matches [before] (either directly or after stripping `hybridPointer` that `withSplice` cleared),
     *  so `takeOut` can restore the original `_meta.json` bytes verbatim when nothing else changed. */
    fun matchesBefore(before: JsonObject?, after: JsonObject): Boolean =
        before != null && (before == after || JsonObject(before - HYBRID_POINTER_KEY) == after)

    /** Strips a stale `hybridPointer` from [config]'s `_meta.json` when present; returns true if rewritten. */
    fun clearHybridPointer(config: DesktopAppConfig): Boolean {
        val meta = files.read(config.meta) ?: return false
        if (HYBRID_POINTER_KEY !in meta) return false
        files.write(config.meta, JsonObject(meta - HYBRID_POINTER_KEY))
        return true
    }

    /** Repairs every side-by-side library in [beside] that still carries `splice-side-by-side`: if it was applied and
     *  pointed at [door], replaces it with the valid UUID [SIDE_BY_SIDE_CONFIG_ID] using [helper] (or [laidHelper]
     *  when already laid); otherwise removes the unread legacy debris. Returns true if any library changed. */
    fun repairAll(
        beside: List<DesktopAppLibrary>,
        door: String,
        helper: DesktopPrograms,
        laidHelper: Path? = null,
    ): Boolean {
        var laid = laidHelper
        var changed = false
        for (library in beside) {
            val config = library.config
            val meta = files.read(config.meta)
            val wasAppliedOnDoor = meta?.let(config::applied) == LEGACY_SIDE_BY_SIDE_ID &&
                library.doorOf(LEGACY_SIDE_BY_SIDE_ID)?.trimEnd('/') == door.trimEnd('/')
            val retired = retire(config)
            if (wasAppliedOnDoor) {
                val program = laid ?: helper.lay(door).also { laid = it }
                library.putIn(SIDE_BY_SIDE_CONFIG_ID, door, program, held = null)
                changed = true
            } else if (retired) {
                changed = true
            }
        }
        return changed
    }
}

// The non-UUID id an earlier 0.7.0 build wrote into side-by-side profiles, which Claude Desktop never reads.
internal const val LEGACY_SIDE_BY_SIDE_ID: String = "splice-side-by-side"
