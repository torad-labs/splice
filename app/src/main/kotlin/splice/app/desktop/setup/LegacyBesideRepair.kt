// Retires the positively identified legacy non-UUID config id (`splice-side-by-side`), restores `_meta.json`
// byte-for-byte on `splice desktop off`, and clears stale `hybridPointer` entries in Claude Desktop `_meta.json`.
// Claude Desktop only reads 36-character lowercase UUID config ids (`DesktopConfigId.valid`) and prefers
// `hybridPointer` over `appliedId`, so leaving either behind sends Desktop to claude.ai instead of Splice's door.
package splice.app.desktop.setup

import kotlinx.serialization.json.JsonObject
import splice.app.desktop.record.DesktopAppRecord
import splice.client.desktop.DesktopAppConfig
import splice.client.desktop.DesktopConfigId
import splice.client.desktop.HYBRID_POINTER_KEY
import splice.core.util.Cancellables
import splice.core.util.HandledFailures
import java.nio.file.Files
import java.nio.file.LinkOption
import java.nio.file.Path

internal class LegacyBesideRepair(private val files: DesktopLibraryFiles = DesktopLibraryFiles()) {
    /** Removes `splice-side-by-side.json` and its `_meta.json` entry from [config] only when positively present,
     *  leaving profiles that never held Splice (and any unknown fields such as `hybridPointer`) untouched. */
    fun retire(config: DesktopAppConfig): Boolean {
        val legacyFile = DesktopConfigId.safeFile(config, LEGACY_SIDE_BY_SIDE_ID)
        val hasFile = legacyFile != null && Files.exists(legacyFile, LinkOption.NOFOLLOW_LINKS)
        val meta = files.read(config.meta)
        val without = meta?.let { config.withoutSplice(it, LEGACY_SIDE_BY_SIDE_ID, previous = null) }
        val metaChanged = meta != null && without != meta
        val removedFile = if (hasFile) Files.deleteIfExists(legacyFile) else false
        if (metaChanged && without != null) {
            if (config.empty(without)) Files.deleteIfExists(config.meta) else files.write(config.meta, without)
        }
        return removedFile || metaChanged
    }

    /** Computes the pre-on `_meta.json` snapshot for [config]: keeps [raw] verbatim when no legacy
     *  `splice-side-by-side` entry was present, and otherwise stores the cleaned baseline (preserving `hybridPointer`
     *  and other user entries without referencing the retired legacy file). */
    fun cleanMetaAndSnapshot(
        config: DesktopAppConfig,
        raw: String?,
        meta: JsonObject?,
    ): Pair<JsonObject?, String?> {
        if (meta == null) return null to raw
        val clean = config.withoutSplice(meta, LEGACY_SIDE_BY_SIDE_ID, previous = null)
        val snapshot = when {
            clean == meta -> raw
            config.empty(clean) -> null
            else -> files.encode(clean)
        }
        return clean to snapshot
    }

    /** Restores [config]'s `_meta.json` on `takeOut`: compares the live [meta] against the expected installed document
     *  so an unchanged install restores [held]'s exact original bytes (including `appliedId: null` and `hybridPointer`),
     *  and merges only Splice's edits when the user modified `_meta.json` meanwhile. */
    fun restoreMeta(config: DesktopAppConfig, id: String, held: DesktopAppRecord, meta: JsonObject) {
        val beforeRaw = held.metaBefore
        val beforeObj = beforeRaw?.let(files::parsed)
        val selectionUnchanged = beforeObj?.let(config::applied) == held.replacedApplied
        val expected = if (selectionUnchanged && DesktopConfigId.valid(id)) config.withSplice(beforeObj, id) else null
        when {
            expected != null && meta == expected && beforeRaw != null -> files.writeText(config.meta, beforeRaw)
            expected != null && meta == expected -> Files.deleteIfExists(config.meta)
            else -> writeMergedMeta(config, id, held, meta, beforeObj)
        }
    }

    private fun writeMergedMeta(
        config: DesktopAppConfig,
        id: String,
        held: DesktopAppRecord,
        meta: JsonObject,
        beforeObj: JsonObject?,
    ) {
        val removed = config.withoutSplice(meta, id, held.replacedApplied)
        val priorHybrid = beforeObj?.get(HYBRID_POINTER_KEY)
        val missingHybrid = priorHybrid != null && HYBRID_POINTER_KEY !in removed
        val restored = if (missingHybrid && config.applied(removed) == null) {
            JsonObject(removed + (HYBRID_POINTER_KEY to priorHybrid))
        } else {
            removed
        }
        if (held.metaBefore == null && config.empty(restored)) {
            Files.deleteIfExists(config.meta)
        } else {
            files.write(config.meta, restored)
        }
    }

    /** Strips a stale `hybridPointer` from [config]'s `_meta.json` when present; returns true if rewritten. */
    fun clearHybridPointer(config: DesktopAppConfig): Boolean {
        val meta = files.read(config.meta) ?: return false
        if (HYBRID_POINTER_KEY !in meta) return false
        files.write(config.meta, JsonObject(meta - HYBRID_POINTER_KEY))
        return true
    }

    /** Repairs every side-by-side library in [beside] that still carries `splice-side-by-side`: if it was applied and
     *  pointed at [door], replaces it with the valid UUID [SIDE_BY_SIDE_CONFIG_ID] using [helper] (or [laidHelper]
     *  when already laid); otherwise removes the unread legacy debris. Fault-isolated per sibling so one unwritable
     *  profile never aborts the rest or orphans primary Desktop state. Returns true if any library changed. */
    fun repairAll(
        beside: List<DesktopAppLibrary>,
        door: String,
        helper: DesktopPrograms,
        laidHelper: Path? = null,
    ): Boolean {
        var laid = laidHelper
        var changed = false
        for (library in beside) {
            val (repaired, updatedLaid) = Cancellables.runCatchingCancellable {
                repairOne(library, door, helper, laid)
            }.onFailure { failure ->
                HandledFailures.record("desktop.repair.sibling", failure)
            }.getOrDefault(false to laid)
            laid = updatedLaid
            if (repaired) changed = true
        }
        return changed
    }

    private fun repairOne(
        library: DesktopAppLibrary,
        door: String,
        helper: DesktopPrograms,
        laidHelper: Path?,
    ): Pair<Boolean, Path?> {
        val config = library.config
        val meta = files.read(config.meta)
        val wasAppliedOnDoor = meta?.let(config::applied) == LEGACY_SIDE_BY_SIDE_ID &&
            library.doorOf(LEGACY_SIDE_BY_SIDE_ID)?.trimEnd('/') == door.trimEnd('/')
        if (wasAppliedOnDoor) {
            val program = laidHelper ?: helper.lay(door)
            library.putIn(SIDE_BY_SIDE_CONFIG_ID, door, program, held = null)
            retire(config)
            return true to program
        }
        val retired = retire(config)
        return retired to laidHelper
    }
}

// The non-UUID id an earlier 0.7.0 build wrote into side-by-side profiles, which Claude Desktop never reads.
internal const val LEGACY_SIDE_BY_SIDE_ID: String = "splice-side-by-side"
