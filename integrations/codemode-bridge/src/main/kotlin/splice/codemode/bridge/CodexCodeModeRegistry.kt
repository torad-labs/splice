// NEW: retains bounded code-mode records, live cells, expiry markers, and stop generations.
//
// V4-287: while it keeps any record, the registry sweeps every [sweepInterval] on a timer
// ([CodeModeTimedSweep]), so a record goes within one interval of its ttl whether or not another turn comes. The timer
// stops once no record is kept, and the next record, or a daemon start that finds records on disk,
// starts it again. A head stop does not stop it: the bridge and its records outlive the stop
// (Provider.onHeadStop), and so does the promise that the records go.
//
// V4-337: what it keeps is decided per conversation ([CodeModeRecordRetention]). A new script made room
// by taking the head's oldest finished record, whatever conversation it belonged to, so on a busy head
// a live conversation lost its first records within the hour, and every later record of it with them.
package splice.codemode.bridge

import kotlinx.coroutines.CancellationException
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonElement
import splice.codemode.bridge.clientscripts.ClientScriptCells
import splice.codemode.bridge.state.CodeModeCellRetention
import splice.codemode.bridge.state.CodeModeExpiredHistory
import splice.codemode.bridge.state.CodeModeHeap
import splice.codemode.bridge.state.CodeModeKeyLocks
import splice.codemode.bridge.state.CodeModeNativeChain
import splice.codemode.bridge.state.CodeModeRecordChanges
import splice.codemode.bridge.state.CodeModeRegistryAccess
import splice.codemode.bridge.state.CodeModeSessionEnd
import splice.codemode.bridge.state.CodeModeSourceEnds
import splice.codemode.bridge.state.CodeModeStartupAdmissions
import splice.codemode.bridge.state.CodeModeTurnStart
import splice.codemode.bridge.state.collection.CodeModeRecordList
import splice.codemode.bridge.state.kept.CodeModeRegistryTrimmer
import splice.codemode.bridge.state.query.CodeModeQueryPreparation
import splice.codemode.bridge.state.query.CodeModeRecordQueries
import splice.codemode.bridge.state.query.CodeModeResultOwners
import splice.codemode.bridge.state.retention.CodeModeAdoption
import splice.codemode.bridge.state.retention.CodeModeRecordCache
import splice.codemode.bridge.state.retention.CodeModeRecordRetention
import splice.codemode.bridge.state.retention.CodeModeRegistrySweep
import splice.codemode.bridge.state.retention.CodeModeSweepOwnership
import splice.codemode.bridge.state.retention.CodeModeSweepRecords
import splice.codemode.bridge.state.retention.CodeModeTimedSweep
import splice.codemode.bridge.state.retention.CodexCodeModeSweeper
import splice.codemode.bridge.state.save.CodeModeStateWrite
import splice.codemode.bridge.stream.CodeModeClientContexts
import splice.codemode.bridge.stream.source.CodeModeSourceRecords
import splice.core.memory.HeapReservations
import splice.upstream.codemode.CodeModeCell
import splice.upstream.codemode.CodeModeResult
import splice.upstream.memory.JvmHeap
import java.util.concurrent.locks.ReentrantLock
import kotlin.concurrent.withLock
import kotlin.time.Duration
internal class CodexCodeModeRegistry(
    private val config: CodeModeBridgeConfig,
    json: Json,
    private val sweepInterval: Duration,
    writer: CodeModeStateWrite? = null,
    private val closeSession: CodeModeSessionEnd = CodeModeSessionEnd {},
    private val heap: HeapReservations = JvmHeap.budget,
) {
    private val monitor = ReentrantLock()
    private val keyLocks = CodeModeKeyLocks()
    private val access = CodeModeRegistryAccess(monitor, keyLocks)
    private val store = if (writer == null) {
        CodexCodeModeStore(config.state, json, config.log, access = access, heap = heap)
    } else {
        CodexCodeModeStore(
            config.state,
            json,
            config.log,
            writer = writer,
            access = access,
            heap = heap,
        )
    }
    internal val records: MutableList<CodeModeRecord>
    private val history: CodeModeExpiredHistory

    init {
        // The boot snapshots must not pin payloads after the live record expires or is purged.
        val loaded = store.load(config.retention.cacheBytes)
        records = CodeModeRecordList(
            loaded.records.map { it.restore().also { record -> CodeModeHeap.own(record, heap) } },
        ).also(CodeModeNativeChain::link)
        history = CodeModeExpiredHistory(loaded.expired.toMutableList(), config.retention.records, heap)
    }
    val nativeCells = splice.codemode.bridge.stream.CodeModeNativeCells()

    /** The yielded scripts of clients that run their own, which hold slots of the same pool. */
    val clientCells = ClientScriptCells()
    private val nativeSessions = splice.codemode.bridge.stream.CodeModeNativeSessions(
        nativeCells,
        config.cellLease.sessionAlive,
        closeSession,
    )
    private val endSession = CodeModeSessionEnd(nativeSessions::closeSession)
    private val retention =
        CodeModeRecordRetention(config.retention, json, config.log, config.cellLease.sessionAlive, endSession)
    private val cells = mutableMapOf<String, CodeModeCell>()
    val startup = CodeModeStartupAdmissions(access, records, history, store, config.clock, cells)

    /** Each conversation's last measured context; after a restart, the newest round its records kept. */
    val contexts = CodeModeClientContexts { key ->
        recordsFor(key).lastOrNull { it.sourceState?.usage != null }?.sourceState?.usage?.value()
    }
    val source = CodeModeSourceRecords(access, records, history, store, contexts)
    val changes = CodeModeRecordChanges(access, records, history, store, cells, startup, config)
    val interruptionRecords = splice.codemode.bridge.state.interrupt.CodeModeInterruptedRecords(
        access,
        records,
        changes,
    )
    private val admissions = startup.entries
    val retainedCells = CodeModeCellRetention(config, access, records, cells, admissions, endSession)
    private val sweeper = CodexCodeModeSweeper(config, records, cells, admissions, history, endSession, retainedCells)
    private val sweepRecords = CodeModeSweepRecords(records, history, retention)
    val cache = CodeModeRecordCache(config, access, sweepRecords, store, heap)

    private val prepareQuery = CodeModeQueryPreparation { key ->
        cache.restore(key)
        val changed = sweeper.sweep(key, key)
        store.save(records, history.entries, retryOnly = !changed, dirtyKeys = setOf(key))
    }
    private val queries = CodeModeRecordQueries(access, records, history, prepareQuery)
    val notifications = splice.codemode.bridge.stream.notifications.CodeModeConversationNotifications(
        splice.codemode.bridge.state.notification.CodeModeNotificationRecords(access, records, changes, prepareQuery),
    )
    val mcpOwners = queries.mcpOwnership
    val timed = CodeModeTimedSweep(
        monitor,
        records,
        history,
        CodeModeRegistrySweep(
            config,
            nativeSessions,
            access,
            sweepRecords,
            store,
            sweeper,
            cache,
        ),
        store,
        config,
        sweepInterval,
    ).also { it.nativeOwned = CodeModeSweepOwnership(nativeCells.services::hasSessions) }

    /** #525 (2026-11-12): a conversation another daemon held at boot is read here at its first turn. */
    val adoption = CodeModeAdoption(access, store, history, timed)

    /** #525: each conversation's files, where a retiring head keeps its holds. */
    val files get() = store.files

    /** #525 (2026-11-13): the conversations let go at the retire, for the list the next daemon's start reads. */
    val letGo get() = store.cold.letGo()

    /** V4-337: where each code-mode turn starts, before its history is built. */
    val turnStart = CodeModeTurnStart(access, sweepRecords, store, config.clock, retainedCells, cache)

    init {
        monitor.withLock {
            val changed = sweeper.sweep() or retention.trim(records, history, config.clock.millis())
            if (changed) store.save(records, history.entries)
            timed.arm()
        }
        cache.trim()
    }

    /** ACTIVE owns visible calls before their result; LOST still needs a result or exact retry. */
    fun owner(
        key: String,
        digest: String,
        resultIds: Set<String>,
        callbackIds: Set<String>,
        excluded: Set<String> = emptySet(),
    ): CodeModeRecord? = queries.owner(key, digest, resultIds, callbackIds, excluded)

    fun recordsFor(key: String): List<CodeModeRecord> = queries.recordsFor(key)

    /** Conversation-aware repository trimmer for Settings clear and history-window cuts. */
    val trimmer: CodeModeRegistryTrimmer =
        CodeModeRegistryTrimmer(access, sweepRecords, store, sweeper, cache, cells, endSession)

    fun completed(key: String, conversationId: String? = null): List<CodeModeRecord> =
        cache.withConversation(key, conversationId) { queries.completed(key, conversationId) }

    fun expiredHistory(key: String, digest: String, ids: Set<String>): Boolean =
        queries.expiredHistory(key, digest, ids)

    fun resultOwners(key: String, ids: Set<String>): CodeModeResultOwners = queries.resultOwners(key, ids)

    fun add(record: CodeModeRecord): Boolean = Admission(record).run()

    /** Admission may evict other keys. Never wait on a second key while holding the first:
     *  release the attempt, wait without the monitor, then re-plan against current state. */
    private inner class Admission(private val record: CodeModeRecord) {
        private var blockedKey: String? = null

        fun run(): Boolean {
            CodeModeHeap.own(record, heap)
            return cache.withConversation(record.key, record.conversationId) { admit() }.also { cache.trim() }
        }

        private fun admit(): Boolean {
            access.withKey(record.key) { cache.restore(record.key) }
            // A failed boot already has durable source; an exact retry reuses its identity.
            startup.resume(record)?.let { return it }
            while (true) {
                val accepted = attempt()
                if (accepted != null) return accepted
                val key = checkNotNull(blockedKey)
                keyLocks.release(key, keyLocks.acquire(key))
            }
        }

        private fun attempt(): Boolean? = CodeModeSourceEnds.unlocked {
            val own = keyLocks.acquire(record.key)
            val held = mutableMapOf<String, CodeModeKeyLocks.Entry>()
            try {
                monitor.withLock {
                    if (sweeper.sweep(record.key, record.key)) {
                        store.save(records, history.entries, dirtyKeys = setOf(record.key))
                    }
                    val plan = plan() ?: return@withLock false
                    plan.changedKeys.filter { it != record.key }.forEach { key ->
                        val entry = keyLocks.tryAcquire(key)
                        if (entry == null) {
                            blockedKey = key
                            return@withLock null
                        }
                        held[key] = entry
                    }
                    val admittedGeneration = startup.generation
                    plan.retireCells(record.key)
                    // Commit evictions first. A failure there must not leave an unexecuted admission on disk.
                    plan.changedKeys.filter { it != record.key }.forEach { key ->
                        store.save(plan.candidate, plan.nextHistory.entries, dirtyKeys = setOf(key))
                        plan.publishEvictions(key)
                    }
                    store.save(
                        plan.candidate,
                        plan.nextHistory.entries,
                        dirtyKeys = setOf(record.key),
                        changedRecord = record.takeIf { plan.onlyAdds(it.key) },
                    )
                    plan.publish(record)
                    admissions[record.id] = admittedGeneration
                    timed.arm()
                    true
                }
            } finally {
                held.forEach { (key, entry) -> keyLocks.release(key, entry) }
                keyLocks.release(record.key, own)
            }
        }

        private fun plan(): AdmissionPlan? {
            // A session id is shared by subagents. Only equal conversation identities prove supersession.
            // Busy keys cannot be retired, even if a completed sibling record also names their engine.
            val busyKeys = sweeper.busyKeys()
            val previous = records.filter {
                it.key != record.key && it.key !in busyKeys &&
                    record.conversationId != null && it.conversationId == record.conversationId
            }
            val candidate = CodeModeRecordList(records)
            val nextHistory = CodeModeExpiredHistory(history.entries.toMutableList(), config.retention.records, heap)
            if (!retention.makeRoom(candidate, nextHistory, record, config.clock.millis())) return null
            candidate += record
            return AdmissionPlan(candidate, nextHistory, previous)
        }
    }

    private inner class AdmissionPlan(
        val candidate: List<CodeModeRecord>,
        val nextHistory: CodeModeExpiredHistory,
        private val previous: List<CodeModeRecord>,
    ) {
        private val parked = previous.filter { it.phase == CodeModePhase.ACTIVE }

        // makeRoom only removes records and remembers those removals. An append without an eviction leaves
        // every expiry marker untouched; hashing their result-id sets here made each new script pay for the
        // entire head's expired history while holding its shared monitor.
        private val evicted = if (candidate.size > records.size) {
            emptySet()
        } else {
            (records.map(CodeModeRecord::id) - candidate.map(CodeModeRecord::id).toSet()).toSet()
        }
        private val evictedKeys = if (evicted.isEmpty()) {
            emptySet()
        } else {
            records.filter { it.id in evicted }.mapTo(mutableSetOf(), CodeModeRecord::key)
        }
        private val removedMarkers = if (evicted.isEmpty()) {
            emptySet()
        } else {
            (history.entries - nextHistory.entries.toSet()).toSet()
        }
        private val addedMarkers = if (evicted.isEmpty()) {
            emptyList()
        } else {
            history.entries.toHashSet().let { before -> nextHistory.entries.filterNot { it in before } }
        }
        val changedKeys = setOf(candidate.last().key) + evictedKeys +
            removedMarkers.map(CodeModeExpiredSnapshot::key) + previous.map(CodeModeRecord::key)

        fun retireCells(key: String) {
            parked.forEach {
                retainedCells.park(it, "code-mode parked program replaced by a newer program in its session")
            }
            (previous.map(CodeModeRecord::key).toSet() - key - parked.map(CodeModeRecord::key).toSet())
                .forEach(endSession::invoke)
        }

        fun onlyAdds(key: String): Boolean =
            parked.none { it.key == key } && key !in evictedKeys &&
                removedMarkers.none { it.key == key } && addedMarkers.none { it.key == key }

        fun publishEvictions(key: String) {
            if (key in evictedKeys) {
                records.filter { it.key == key && it.id in evicted }.forEach { record ->
                    CodeModeSourceEnds.defer(record.live.sourceEnd)
                    record.live.sourceEnd = null
                }
                val removed = records.removeAll { it.key == key && it.id in evicted }
                if (removed && records.none { it.key == key }) endSession(key)
            }
            if (removedMarkers.isNotEmpty()) history.entries.removeAll { it.key == key && it in removedMarkers }
            history.entries.addAll(addedMarkers.filter { it.key == key })
        }

        fun publish(record: CodeModeRecord) {
            publishEvictions(record.key)
            records.add(record)
        }
    }

    fun attach(record: CodeModeRecord, cell: CodeModeCell): Boolean = startup.attach(record, cell)

    fun cell(record: CodeModeRecord): CodeModeCell? = access.withKey(record.key) { cells[record.id] }

    /** Retries a failed whole-head carry; a known record's conversation saves through [changes]. */
    fun save() {
        monitor.withLock { store.save(records, history.entries) }
    }

    fun complete(record: CodeModeRecord, output: String, nativeOutput: kotlinx.serialization.json.JsonElement? = null) =
        changes.complete(record, output, nativeOutput)

    fun lose(record: CodeModeRecord, message: String, cancellation: CancellationException? = null) =
        changes.lose(record, message, cancellation)

    fun onHeadStop() {
        try {
            changes.onHeadStop()
        } finally {
            nativeCells.close()
        }
    }

    /** Gives a full [pool] a slot back for a script of either path: a parked callback's, else that of the client-run
     *  script nobody has read for longest. False when there is neither to close. */
    fun freeSlot(pool: String): Boolean = evictIdleCell(pool) != null || clientCells.closeOldest()

    /** The pool's next victim is chosen across every key, then chosen again once its key is held: a cell that resumed
     *  and parked again, or an owner that registered, while the key was awaited sends the choice to the new winner's
     *  key, so a live cell goes only when it is still the last choice. Churn that outlasts every recheck refuses. */
    fun evictIdleCell(pool: String = ""): CodeModeRecord? {
        var key = monitor.withLock { retainedCells.capacityCandidates().firstOrNull()?.second?.key } ?: return null
        repeat(EVICTION_RECHECKS) {
            val (victim, moved) = access.withKey<Pair<CodeModeRecord?, String?>>(key) {
                val winner = retainedCells.capacityCandidates().firstOrNull()
                when {
                    winner == null -> null to null
                    winner.second.key != key -> null to winner.second.key
                    else -> retainedCells.evict(winner, pool).also {
                        store.save(records, history.entries, dirtyKeys = setOf(key))
                    } to null
                }
            }
            key = moved ?: return victim
        }
        return null
    }

    /** V4-179: [media] holds the follow-up items rendered for each supplied result; see [CodeModeAccepted.accept]. */
    fun acceptResults(
        record: CodeModeRecord,
        digest: String,
        supplied: Map<String, CodeModeResult>,
        media: Map<String, List<JsonElement>> = emptyMap(),
        clientOutputDigests: Map<String, String> = emptyMap(),
    ) = changes.acceptResults(record, digest, supplied, media, clientOutputDigests)
}

// One recheck per key a busy pool can move its choice to before this admission refuses; real churn settles in one or two.
private const val EVICTION_RECHECKS = 8
