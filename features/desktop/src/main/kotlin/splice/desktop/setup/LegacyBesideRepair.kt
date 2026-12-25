// Retires the positively identified legacy non-UUID config id (`splice-side-by-side`), prepares durable pre-mutation
// recovery records (preserving both the cleaned restore baseline and raw pre-repair bytes), restores `_meta.json`
// byte-for-byte on `splice desktop off`, and clears stale `hybridPointer` entries in Claude Desktop `_meta.json`.
package splice.desktop.setup

import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import splice.client.desktop.DesktopAppConfig
import splice.client.desktop.DesktopConfigId
import splice.client.desktop.HYBRID_POINTER_KEY
import splice.core.util.Cancellables
import splice.core.util.HandledFailures
import splice.desktop.record.DesktopAppRecord
import java.nio.file.Files
import java.nio.file.LinkOption
import java.nio.file.Path

/** Pre-computed recovery plan captured before mutating Desktop's live `_meta.json`. */
public data class DesktopPutInPlan(
    public val cleanMeta: JsonObject?,
    public val record: DesktopAppRecord,
    public val replacedName: String?,
)

public class LegacyBesideRepair(private val files: DesktopLibraryFiles = DesktopLibraryFiles()) {
    /** Removes `splice-side-by-side.json` and its `_meta.json` entry from [config] only when positively present,
     *  leaving profiles that never held Splice (and any unknown fields such as `hybridPointer`) untouched. */
    public fun retire(config: DesktopAppConfig): Boolean {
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

    /** Captures the complete displaced selection (including null `appliedId` and any `hybridPointer`) and preserves
     *  both the cleaned restore baseline and original pre-repair raw bytes before touching Desktop's library. */
    public fun preparePutIn(config: DesktopAppConfig, id: String, held: DesktopAppRecord?): DesktopPutInPlan {
        val snap = readSnapshot(config)
        val record = if (held == null) initialRecord(config, snap) else updateHeldRecord(config, id, held, snap)
        val replaced = record.replacedApplied?.let { other ->
            snap.cleanMeta?.let { config.nameOf(it, other) } ?: other
        }
        return DesktopPutInPlan(snap.cleanMeta, record, replaced)
    }

    private fun readSnapshot(config: DesktopAppConfig): SnapshotRead {
        val made = !Files.isDirectory(config.library, LinkOption.NOFOLLOW_LINKS)
        val raw = files.snapshotText(config.meta)
        val meta = raw?.let(files::parsed)
        val legacyConfigRaw = DesktopConfigId.safeFile(config, LEGACY_SIDE_BY_SIDE_ID)?.let(files::snapshotText)
        val (cleanMeta, metaBefore, rawBeforeLegacy) = cleanSnapshot(config, raw, meta, legacyConfigRaw)
        return SnapshotRead(
            made = made,
            meta = meta,
            cleanMeta = cleanMeta,
            metaBefore = metaBefore,
            rawBeforeLegacy = rawBeforeLegacy,
            legacyConfigRaw = legacyConfigRaw,
        )
    }

    private fun initialRecord(config: DesktopAppConfig, snap: SnapshotRead): DesktopAppRecord = DesktopAppRecord(
        replacedApplied = snap.cleanMeta?.let(config::applied),
        metaBefore = snap.metaBefore,
        madeLibrary = snap.made,
        replacedHybrid = snap.cleanMeta?.get(HYBRID_POINTER_KEY),
        replacedHybridCaptured = true,
        rawMetaBeforeLegacyRepair = snap.rawBeforeLegacy,
        rawLegacyConfigBeforeRepair = snap.legacyConfigRaw,
    )

    private fun updateHeldRecord(
        config: DesktopAppConfig,
        id: String,
        held: DesktopAppRecord,
        snap: SnapshotRead,
    ): DesktopAppRecord {
        val withRaw = held.copy(
            rawMetaBeforeLegacyRepair = held.rawMetaBeforeLegacyRepair ?: snap.rawBeforeLegacy,
            rawLegacyConfigBeforeRepair = held.rawLegacyConfigBeforeRepair ?: snap.legacyConfigRaw,
        )
        val rawApplied = snap.meta?.let(config::applied)
        val hybrid = snap.cleanMeta?.get(HYBRID_POINTER_KEY)
        val userChangedSelection = rawApplied != id && rawApplied != LEGACY_SIDE_BY_SIDE_ID
        return when {
            userChangedSelection -> displacedRecord(config, id, withRaw, snap.cleanMeta, hybrid)
            hybrid != null -> withRaw.copy(replacedHybrid = hybrid, replacedHybridCaptured = true)
            else -> withRaw
        }
    }

    private fun displacedRecord(
        config: DesktopAppConfig,
        id: String,
        held: DesktopAppRecord,
        cleanMeta: JsonObject?,
        hybrid: JsonElement?,
    ): DesktopAppRecord {
        val withoutInactive = cleanMeta?.let { config.withoutSplice(it, id, previous = null) }
        val updatedBaseline = when {
            withoutInactive == null -> null
            held.metaBefore == null && config.empty(withoutInactive) -> null
            else -> files.encode(withoutInactive)
        }
        return held.copy(
            replacedApplied = cleanMeta?.let(config::applied)?.takeIf { it != id },
            metaBefore = updatedBaseline,
            replacedHybrid = hybrid,
            replacedHybridCaptured = true,
        )
    }

    private fun cleanSnapshot(
        config: DesktopAppConfig,
        raw: String?,
        meta: JsonObject?,
        legacyConfigRaw: String?,
    ): Triple<JsonObject?, String?, String?> {
        if (meta == null) return Triple(null, raw, if (legacyConfigRaw != null) raw else null)
        val clean = config.withoutSplice(meta, LEGACY_SIDE_BY_SIDE_ID, previous = null)
        if (clean == meta) return Triple(clean, raw, if (legacyConfigRaw != null) raw else null)
        val baseline = if (config.empty(clean)) null else files.encode(clean)
        return Triple(clean, baseline, raw)
    }

    /** Restores [config]'s `_meta.json` on `takeOut`: leaves `_meta.json` untouched if [id] was never applied (e.g.
     *  after an interrupted enable), restores exact saved baseline bytes when the live doc matches an unchanged
     *  install, and otherwise merges Splice's edits cleanly. */
    public fun restoreMeta(config: DesktopAppConfig, id: String, held: DesktopAppRecord, meta: JsonObject) {
        if (config.withoutSplice(meta, id, previous = null) == meta) return
        val beforeRaw = held.metaBefore
        val beforeObj = beforeRaw?.let(files::parsed)
        val targetHybrid = if (held.replacedHybridCaptured) held.replacedHybrid else beforeObj?.get(HYBRID_POINTER_KEY)
        val exactMatch = meta == expectedUnchanged(config, id, held, beforeObj, targetHybrid)
        when {
            exactMatch && beforeRaw != null -> files.writeText(config.meta, beforeRaw)
            exactMatch -> Files.deleteIfExists(config.meta)
            else -> writeMergedMeta(config, id, held, meta, targetHybrid)
        }
    }

    private fun expectedUnchanged(
        config: DesktopAppConfig,
        id: String,
        held: DesktopAppRecord,
        beforeObj: JsonObject?,
        targetHybrid: JsonElement?,
    ): JsonObject? {
        val appliedUnchanged = beforeObj?.let(config::applied) == held.replacedApplied
        val selectionUnchanged = appliedUnchanged && beforeObj?.get(HYBRID_POINTER_KEY) == targetHybrid
        return if (selectionUnchanged && DesktopConfigId.valid(id)) {
            config.withSplice(beforeObj, id)
        } else {
            null
        }
    }

    private fun writeMergedMeta(
        config: DesktopAppConfig,
        id: String,
        held: DesktopAppRecord,
        meta: JsonObject,
        targetHybrid: JsonElement?,
    ) {
        val beforeObj = held.metaBefore?.let(files::parsed)
        val removed = config.withoutSplice(meta, id, held.replacedApplied)
        val restored = if (config.applied(meta) == id) {
            restoreNullAndHybrid(held, removed, beforeObj, targetHybrid)
        } else {
            removed
        }
        if (held.metaBefore == null && config.empty(restored)) {
            Files.deleteIfExists(config.meta)
        } else {
            files.write(config.meta, restored)
        }
    }

    private fun restoreNullAndHybrid(
        held: DesktopAppRecord,
        removed: JsonObject,
        beforeObj: JsonObject?,
        targetHybrid: JsonElement?,
    ): JsonObject {
        val keepExplicitNull = held.replacedApplied == null &&
            beforeObj != null &&
            APPLIED_ID_KEY in beforeObj &&
            APPLIED_ID_KEY !in removed
        val base = if (keepExplicitNull) JsonObject(mapOf(APPLIED_ID_KEY to JsonNull) + removed) else removed
        return if (targetHybrid != null && HYBRID_POINTER_KEY !in base) {
            JsonObject(base + (HYBRID_POINTER_KEY to targetHybrid))
        } else {
            base
        }
    }

    /** Strips a stale `hybridPointer` from [config]'s `_meta.json` when present; returns true if rewritten. */
    public fun clearHybridPointer(config: DesktopAppConfig, beforeClear: HybridRecovery = HybridRecovery {}): Boolean {
        val meta = files.read(config.meta) ?: return false
        val hybrid = meta[HYBRID_POINTER_KEY] ?: return false
        beforeClear.save(hybrid)
        files.write(config.meta, JsonObject(meta - HYBRID_POINTER_KEY))
        return true
    }

    /** Repairs every side-by-side library in [beside] whose applied configuration uses a non-UUID id (which Claude
     *  Desktop rejects): if it pointed at [door], migrates `appliedId` to the valid UUID [SIDE_BY_SIDE_CONFIG_ID] using
     *  [helper] (or [laidHelper] when already laid) while keeping non-`splice-side-by-side` `.json` files intact;
     *  otherwise removes unread `splice-side-by-side` debris. What it writes is written as [revision]
     *  (DesktopAppLibrary.publish). Fault-isolated per sibling so one unwritable profile
     *  never aborts the rest or orphans primary Desktop state. Returns true if any library changed. */
    public fun repairAll(
        beside: List<DesktopAppLibrary>,
        door: String,
        helper: DesktopPrograms,
        laidHelper: Path? = null,
        revision: String? = null,
    ): Boolean {
        var laid = laidHelper
        var changed = false
        for (library in beside) {
            val (repaired, updatedLaid) = Cancellables.runCatchingCancellable {
                repairOne(library, door, helper, laid, revision)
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
        revision: String?,
    ): Pair<Boolean, Path?> {
        val config = library.config
        val applied = files.read(config.meta)?.let(config::applied)
        val currentDoor = applied?.let(library::doorOf)?.trimEnd('/')
        val targetDoor = door.trimEnd('/')
        val nonUuid = applied != null && !DesktopConfigId.valid(applied) && currentDoor == targetDoor
        val portChanged = applied == SIDE_BY_SIDE_CONFIG_ID && currentDoor != null && currentDoor != targetDoor
        if (!nonUuid && !portChanged) return retire(config) to laidHelper
        val program = laidHelper ?: helper.lay(door)
        if (nonUuid) {
            library.putIn(SIDE_BY_SIDE_CONFIG_ID, door, program, held = null, revision = revision)
        } else {
            library.rewrite(SIDE_BY_SIDE_CONFIG_ID, door, program, revision)
        }
        retire(config)
        return true to program
    }
}

// The non-UUID id an earlier 0.7.0 build wrote into side-by-side profiles, which Claude Desktop never reads.
internal const val LEGACY_SIDE_BY_SIDE_ID: String = "splice-side-by-side"
private const val APPLIED_ID_KEY: String = "appliedId"

private data class SnapshotRead(
    val made: Boolean,
    val meta: JsonObject?,
    val cleanMeta: JsonObject?,
    val metaBefore: String?,
    val rawBeforeLegacy: String?,
    val legacyConfigRaw: String?,
)

public fun interface HybridRecovery {
    public fun save(hybrid: JsonElement)
}
