// NEW: W3-Cleanup — conversation-aware trim and clear over a live CodexCodeModeRegistry.
// Trims execution records and expiry markers through the registry's locks and store owner instead of
// unlinking files externally, sparing active turns, running cells, and handover-held conversations.
package splice.codemode.bridge.state.kept

import splice.codemode.bridge.CodeModeExpiredSnapshot
import splice.codemode.bridge.CodeModeRecord
import splice.codemode.bridge.CodexCodeModeStore
import splice.codemode.bridge.state.CodeModeRegistryAccess
import splice.codemode.bridge.state.CodeModeSessionEnd
import splice.codemode.bridge.state.collection.CodeModeRecordKeys
import splice.codemode.bridge.state.letgo.CODE_MODE_LET_GO_FILE
import splice.codemode.bridge.state.retention.CodeModeRecordCache
import splice.codemode.bridge.state.retention.CodeModeSweepRecords
import splice.codemode.bridge.state.retention.CodexCodeModeSweeper
import splice.core.util.HandledFailures
import splice.upstream.codemode.CodeModeCell
import java.nio.file.Files
import java.nio.file.LinkOption.NOFOLLOW_LINKS
import java.nio.file.NoSuchFileException
import kotlin.concurrent.withLock

/** Conversation-aware repository trimmer for a live Code Mode registry and its backing store. */
internal class CodeModeRegistryTrimmer(
    private val access: CodeModeRegistryAccess,
    private val state: CodeModeSweepRecords,
    private val store: CodexCodeModeStore,
    private val sweeper: CodexCodeModeSweeper,
    private val cache: CodeModeRecordCache,
    private val cells: MutableMap<String, CodeModeCell>,
    private val closeSession: CodeModeSessionEnd,
) {
    fun busyKeys(): Set<String> = access.monitor.withLock { sweeper.busyKeys() }

    /** Trims durable records and expiry markers last active before [beforeMs], sparing the [active] conversations. */
    fun trimBefore(beforeMs: Long, active: CodeModeActiveConversations) {
        val candidates = candidateKeys(active())
        var anyTrimmed = false
        for (key in candidates) {
            if (trimKey(key, beforeMs, active)) anyTrimmed = true
        }
        if (anyTrimmed) {
            Files.deleteIfExists(store.location.dir.resolve(CODE_MODE_LET_GO_FILE))
        }
        trimLegacy(beforeMs)
    }

    private fun candidateKeys(protectedKeys: Set<String>): Set<String> = access.monitor.withLock {
        val busy = sweeper.busyKeys() + protectedKeys
        val all = buildSet {
            state.records.mapTo(this, CodeModeRecord::key)
            state.history.entries.mapTo(this, CodeModeExpiredSnapshot::key)
            addAll(store.cold.keys)
            addAll(store.pendingKeys)
        }
        all - busy
    }

    private fun trimKey(key: String, beforeMs: Long, active: CodeModeActiveConversations): Boolean {
        var trimmed = false
        access.tryKey(key) {
            if (!isGuarded(key, active())) {
                trimmed = if (key in store.cold) trimColdKey(key, beforeMs) else trimHotKey(key, beforeMs)
            }
        }
        return trimmed
    }

    private fun isGuarded(key: String, protectedKeys: Set<String>): Boolean {
        val active = key in protectedKeys || key in sweeper.busyKeys()
        val unowned = !store.files.writes.allows(key) || store.files.held.holds(store.files.path(key))
        return active || unowned
    }

    private fun trimColdKey(key: String, beforeMs: Long): Boolean {
        val entry = store.cold.index[key]
        val allRecordsOld = entry != null && entry.updatedAt < beforeMs
        val hasOldMarkers = entry != null && state.history.entries.any { it.key == key && it.expiredAt < beforeMs }
        if (!allRecordsOld && !hasOldMarkers) return false
        if (allRecordsOld) {
            state.history.entries.removeAll { it.key == key && it.expiredAt < beforeMs }
            if (state.history.entries.none { it.key == key }) {
                store.purgeKey(key)
                return true
            }
        }
        cache.restore(key)
        return trimHotKey(key, beforeMs)
    }

    private fun trimHotKey(key: String, beforeMs: Long): Boolean {
        val keyRecords = CodeModeRecordKeys.of(state.records, key)
        val recordsDropped = dropIfOlder(key, keyRecords, beforeMs)
        val markersDropped = state.history.entries.removeAll { it.key == key && it.expiredAt < beforeMs }
        val changed = recordsDropped || markersDropped
        if (!changed && !hasOnlyStaleDiskCopy(key, keyRecords, beforeMs)) return false
        commitKeyTrim(key)
        return true
    }

    private fun dropIfOlder(key: String, keyRecords: List<CodeModeRecord>, beforeMs: Long): Boolean {
        val newestRecord = keyRecords.maxOfOrNull { it.progress.updatedAt }
        if (newestRecord == null || newestRecord >= beforeMs) return false
        dropRecords(key, keyRecords)
        return true
    }

    private fun commitKeyTrim(key: String) {
        val remaining = CodeModeRecordKeys.of(state.records, key).isNotEmpty() ||
            state.history.entries.any { it.key == key }
        if (remaining) {
            store.save(state.records, state.history.entries, dirtyKeys = setOf(key))
        } else {
            store.purgeKey(key)
        }
    }

    private fun dropRecords(key: String, keyRecords: List<CodeModeRecord>) {
        keyRecords.forEach { record ->
            record.endSource()
            cells.remove(record.id)?.close()
        }
        state.records.removeAll(keyRecords.toSet())
        closeSession(key)
    }

    private fun hasOnlyStaleDiskCopy(
        key: String,
        keyRecords: List<CodeModeRecord>,
        beforeMs: Long,
    ): Boolean {
        if (keyRecords.isNotEmpty() || state.history.entries.any { it.key == key }) return false
        val kept = store.cold.committed(key)
        return kept?.allActivityBefore(beforeMs) == true || (kept == null && key in store.pendingKeys)
    }

    private fun trimLegacy(beforeMs: Long) {
        val legacy = store.location.legacyFile
        if (!Files.isRegularFile(legacy, NOFOLLOW_LINKS)) return
        val modified = try {
            Files.getLastModifiedTime(legacy, NOFOLLOW_LINKS).toMillis()
        } catch (failure: NoSuchFileException) {
            HandledFailures.record("codex.registry_trimmer.legacy_vanished", failure)
            return
        }
        if (modified < beforeMs) {
            Files.deleteIfExists(legacy)
        }
    }
}
