// NEW: parked workers have monotonic leases; nested callback and runtime borrowers prevent reclamation.
package splice.codemode.bridge.state

import splice.codemode.bridge.CodeModeBridgeConfig
import splice.codemode.bridge.CodeModePhase
import splice.codemode.bridge.CodeModeRecord
import splice.codemode.bridge.state.collection.CodeModeRecordKeys
import splice.codemode.bridge.state.diagnostics.CODE_MODE_RECORD_LOG_CHARS
import splice.codemode.bridge.state.lease.CodeModeSessionAlive
import splice.upstream.codemode.CodeModeCell
import kotlin.concurrent.withLock
import kotlin.time.Duration.Companion.minutes

// why: a parked cell holds its engine, and one held engine keeps its whole host JVM (400-600 MB resident). The timed
// sweep frees an unknown session's non-native cell after this long idle: at 30 minutes, 14 hosts held 5.5 GB on
// Oct 15 with almost nothing executing. A session the registry vouches for is never swept, and an executing or
// borrowed cell never is. A full pool does not wait for this bound (see [CodeModeCellRetention.capacityCandidates]).
private val CELL_IDLE_MS = 5.minutes.inWholeMilliseconds

/** Runs under the registry monitor. Persistence remains the registry's conversation-key transaction. */
internal class CodeModeCellRetention(
    private val config: CodeModeBridgeConfig,
    private val access: CodeModeRegistryAccess,
    private val records: List<CodeModeRecord>,
    private val cells: MutableMap<String, CodeModeCell>,
    private val admissions: MutableMap<String, Long>,
    private val closeSession: CodeModeSessionEnd,
) {
    /** Resume holds this lease through validation and result application; the runtime may borrow again. */
    fun acquire(record: CodeModeRecord): CodeModeCell? = access.withKey(record.key) {
        cells[record.id]?.takeIf { record.phase == CodeModePhase.ACTIVE }?.also {
            record.live.cellBorrowers++
            record.live.cellIdleSince = null
            record.live.cellOwner = null
            alive(record)
        }
    }

    fun release(record: CodeModeRecord) = access.withKey(record.key) {
        if (record.live.cellBorrowers > 0) record.live.cellBorrowers--
        if (record.live.cellBorrowers != 0) return@withKey
        if (record.phase != CodeModePhase.ACTIVE) return@withKey
        cells[record.id]?.let {
            record.live.cellIdleSince = config.cellLease.clock()
            record.live.cellOwner = record.sessionId?.let(config.cellLease.sessionAlive::owner)
            alive(record)
        }
    }

    /** Source-only death cleanup remains valid. A request never ages out its own retained worker. */
    fun sweep(key: String?, protectedKey: String? = null): Boolean {
        val idle = ranked(key, CELL_IDLE_MS).filter { (priority, record) ->
            priority < 2 && (record.id !in cells || record.key != protectedKey)
        }
        idle.forEach { (priority, record) -> park(record, reasons[priority], reclaim = true) }
        return idle.isNotEmpty()
    }

    /** A full pool reclaims a parked callback before it refuses a new script. Every parked callback that is
     *  not executing or borrowed may yield, in [CodeModePressureTier] order, least recently used first within each
     *  tier; yielded engines are not records here and stay. On Dec 16, 56 parked cells held the whole budget, none
     *  executing, and every new script failed to start for 13 minutes; finished subagents' cells under live parents
     *  are the ones that pile up. */
    fun capacityCandidates(key: String? = null): List<Pair<CodeModePressureTier, CodeModeRecord>> =
        (if (key == null) records else CodeModeRecordKeys.of(records, key))
            .filter { it.phase == CodeModePhase.ACTIVE && it.id in cells && !running(it) }
            .map { CodeModePressure.tier(it, config.cellLease.sessionAlive) to it }
            .sortedWith(compareBy({ it.first }, { it.second.live.cellIdleSince ?: Long.MIN_VALUE }))

    /** [pool] is the refusal that made room necessary; the reclaimed program's record carries it, so its client reads
     *  why its paused program is gone and how full the pool was. */
    fun evict(candidate: Pair<CodeModePressureTier, CodeModeRecord>, pool: String = ""): CodeModeRecord {
        val (tier, victim) = candidate
        val full = pool.takeIf(String::isNotBlank)?.let { " ($it)" }.orEmpty()
        park(victim, "${tier.reason} to admit a newer script$full", reclaim = true)
        return victim
    }

    fun running(
        record: CodeModeRecord,
        protection: CodeModeCellProtection = CodeModeCellProtection.EXECUTION,
    ): Boolean {
        val foreground = record.live.cellBorrowers > 0 || (record.id in cells && record.live.cellIdleSince == null)
        return when (protection) {
            CodeModeCellProtection.EXECUTION -> foreground
            CodeModeCellProtection.SESSION_OWNED ->
                foreground ||
                    CodeModeNativeCellLifetime.retained(
                        cells[record.id],
                        record.ownerAlive(config.cellLease.sessionAlive),
                    )
        }
    }

    fun supersede(key: String, digest: String, continued: Set<String>): Boolean {
        val stale = CodeModeRecordKeys.of(records, key).filter {
            it.phase == CodeModePhase.ACTIVE && it.id in cells && !running(it) &&
                it.progress.lastDigest != digest && it.id !in continued
        }
        stale.forEach {
            it.live.sourceEnd?.claimClient()
            park(it, "code-mode parked program was superseded by the client's later history")
        }
        return stale.isNotEmpty()
    }

    fun logRefusal() = access.monitor.withLock {
        val retained = records.filter { it.phase == CodeModePhase.ACTIVE && it.id in cells }
        val liveness = retained.map { it.ownerAlive(config.cellLease.sessionAlive) }
        val oldest = retained.mapNotNull { it.live.cellIdleSince }.minOrNull()
        val age = oldest?.let { (config.cellLease.clock() - it).coerceAtLeast(0) } ?: 0
        config.log(
            "[code-mode] pool refusal: retained=${retained.size} " +
                "dead=${liveness.count { it == false }} unknown=${liveness.count { it == null }} " +
                "alive=${liveness.count { it == true }} executing=${retained.count { running(it) }} " +
                "oldestIdleMs=$age",
        )
    }

    private fun ranked(key: String?, bound: Long): List<Pair<Int, CodeModeRecord>> =
        (if (key == null) records else CodeModeRecordKeys.of(records, key)).mapNotNull { record ->
            rank(record, bound)?.let { it to record }
        }.sortedWith(compareBy({ it.first }, { it.second.live.cellIdleSince ?: Long.MIN_VALUE }))

    private fun rank(record: CodeModeRecord, bound: Long): Int? {
        if (record.phase != CodeModePhase.ACTIVE || running(record)) return null
        val owner = record.ownerAlive(config.cellLease.sessionAlive)
        if (CodeModeNativeCellLifetime.retained(cells[record.id], owner)) return null
        val liveness = alive(record, owner)
        return when {
            liveness == false -> if (record.id in cells || record.live.sourceEnd != null) 0 else null
            record.id !in cells -> null
            else -> idleRank(record, liveness, bound)
        }
    }

    private fun idleRank(record: CodeModeRecord, liveness: Boolean?, bound: Long): Int? {
        val idle = record.live.cellIdleSince ?: return null
        val since = if (liveness == null) maxOf(idle, record.live.cellLastAliveAt ?: idle) else idle
        return when {
            config.cellLease.clock() - since < bound -> null
            liveness == null -> 1
            else -> 2
        }
    }

    // why: a live session idle at its prompt is not running the calls its parked cell waits on (an interrupted turn
    // leaves the cell parked), so its cell takes the unknown lease from the last moment the session was seen at work;
    // only cells read it, and a busy or waiting session keeps its cell however long it is quiet.
    private fun alive(
        record: CodeModeRecord,
        owner: Boolean? = record.ownerAlive(config.cellLease.sessionAlive),
    ): Boolean? =
        owner?.takeUnless { it && record.sessionId?.let(config.cellLease.sessionIdle::invoke) == true }
            .also { if (it == true) record.live.cellLastAliveAt = config.cellLease.clock() }

    private val reasons = listOf(
        "code-mode cell closed after its session ended",
        "code-mode cell closed after unknown session exceeded its idle lifetime",
    )

    fun closeEmpty(key: String) {
        if (CodeModeRecordKeys.of(records, key).isEmpty()) closeSession(key)
    }

    /** A park is not a use: keep the record's last-use timestamp and all no-rerun callback evidence. A [reclaim] takes
     *  back a cell its session no longer vouches for. It is no client's cut, so a round still streaming toward its
     *  posting step's row is let go to its terminal, which bills that row the round's usage, and closing its cell then
     *  frees only the engine. Ending its lease, or closing its cell, cancelled the round, and the row was released with
     *  a cut and none of it (rounds 14 and 15 of #247). A newer program or a
     *  superseding history is the client's own cut, which the lease's end gives to the step that made it. */
    fun park(record: CodeModeRecord, message: String, reclaim: Boolean = false) {
        check(!running(record)) { "an executing code-mode cell cannot be reclaimed" }
        admissions.remove(record.id)
        record.phase = CodeModePhase.LOST
        record.live.cellStartedAt = null
        CodeModeRecordErrors.replace(record, "$message; source was not rerun")
        record.live.sourceEnd?.let { lease ->
            if (reclaim && lease.owed) lease.release() else CodeModeSourceEnds.defer(lease)
        }
        record.live.sourceEnd = null
        cells.remove(record.id)?.close()
        record.live.cellIdleSince = null
        val live = CodeModeRecordKeys.of(records, record.key).any { it.phase == CodeModePhase.ACTIVE }
        if (!live) closeSession(record.key)
        config.log(
            "[code-mode] ${record.id.take(CODE_MODE_RECORD_LOG_CHARS)} (outer ${record.origin.outerCallId}): $message",
        )
    }
}

/** Native continuation ownership is independent of execution-history age and unknown-session idle leases. */
internal object CodeModeNativeCellLifetime {
    fun retained(cell: CodeModeCell?, alive: Boolean?): Boolean {
        val native = cell is splice.codemode.bridge.stream.CodeModeNativeObservation ||
            (cell as? splice.codemode.bridge.stream.CodeModeStreamingCell)?.nativeObservation != null
        return native && alive != false
    }
}

/** The order a full pool takes parked cells back in, first to last, and what the reclaimed program's client reads. */
internal enum class CodeModePressureTier(val reason: String) {
    ENDED("code-mode cell closed after its session ended"),
    OWNER_EXITED("code-mode cell closed under pool pressure after its owner process exited"),
    UNKNOWN_OWNER(
        "code-mode cell of an unknown session closed under pool pressure as the least recently used parked cell",
    ),
    SUBAGENT(
        "code-mode cell of a live session's subagent closed under pool pressure as the least recently used parked " +
            "cell; values the session stored are kept",
    ),
    LIVE(
        "code-mode cell of a live session closed under pool pressure: no lower-priority parked callback was " +
            "available; this was the least recently used live one; its paused program is gone, values the session " +
            "stored are kept",
    ),
}

internal object CodeModePressure {
    // A witnessed owner whose process still runs is live even when its registration is gone (#1100).
    fun tier(record: CodeModeRecord, alive: CodeModeSessionAlive): CodeModePressureTier {
        val registered = record.sessionId?.let(alive::invoke)
        val owner = registered ?: record.ownerAlive(CodeModeSessionAlive { null })
        return when {
            registered == false -> CodeModePressureTier.ENDED
            owner == false -> CodeModePressureTier.OWNER_EXITED
            owner == null && record.live.cellOwner == null -> CodeModePressureTier.UNKNOWN_OWNER
            record.live.subagent -> CodeModePressureTier.SUBAGENT
            else -> CodeModePressureTier.LIVE
        }
    }
}

internal enum class CodeModeCellProtection { EXECUTION, SESSION_OWNED }
