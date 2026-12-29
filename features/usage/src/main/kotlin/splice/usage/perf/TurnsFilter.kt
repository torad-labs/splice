// NEW: V4-444, which rows of a head's window one GET /api/perf/turns asks for. The console's Requests list
// filters HERE, over the whole window and before the newest-n clamp. A filter run in the browser over
// the slice the route already cut finds nothing older than the slice: the header counted 3 failed
// requests in the last hour while "Failed" listed none.
package splice.usage.perf

import io.ktor.http.Parameters
import splice.core.perf.OutcomeTags
import splice.core.perf.PerfKeys

/** Read-side selectors besides an exact recorded tag, shared with the summary classification. */
private const val FAILED = "failed"
private const val STOPPED = "stopped"

/** The `project` value that asks for the requests that ran in no project. */
private const val NO_PROJECT = "none"

/** The `project` value that asks for the Compare models sends, which belong to no project and have their own group. */
private const val COMPARE_SENDS = "compare"

/** A field a link may ask to be missing, so the requests nothing attributed can be listed without inventing a name. */
internal enum class Unattributed(val wire: String) { MODEL("model"), ACCOUNT("account") }

/** What a request WAITED THROUGH, so the pages that name a wait can open the requests that had it (BUILD.md: "the
 *  silences waited out and the answers resumed", "the requests that waited in line"). Each is a floor in milliseconds
 *  or a flag, and each reads the counter the turn already recorded:
 *
 *   [silenceMs]   the longest upstream silence this request sat through (UP_GAP_MAX_MS), at or over this
 *   [queuedMs]    how long the gate HELD it because its command's limit was full (ADMIT_HELD_MS), at or over this;
 *                 a request that went straight in carries no hold and never matches, even at 0
 *   [resumed]     whether splice re-anchored it at all (REANCHORS), true for the ones it did and false for the rest
 *   [startedOver] whether any of those re-anchors re-posted the request verbatim (REANCHORS_FROM_SCRATCH), which is
 *                 a round STARTED OVER rather than an answer resumed from its partial
 *
 *  A row that never carried the counter waited through nothing, so it reads as zero and a floor above zero leaves it
 *  out — which is the question "show me the ones that waited" asking for exactly the ones that did. */
internal data class TurnsWaits(
    val silenceMs: Long? = null,
    val queuedMs: Long? = null,
    val resumed: Boolean? = null,
    val startedOver: Boolean? = null,
    val test: TurnsTest? = null,
) {
    fun matches(row: PerfRow): Boolean = listOf(
        silenceMs == null || counted(row, PerfKeys.UP_GAP_MAX_MS) >= silenceMs,
        queuedMs == null || (row.fields[PerfKeys.ADMIT_HELD_MS] ?: -1L) >= queuedMs,
        resumed == null || (counted(row, PerfKeys.REANCHORS) > 0) == resumed,
        startedOver == null || (counted(row, PerfKeys.REANCHORS_FROM_SCRATCH) > 0) == startedOver,
        test == null || test.matches(row, silenceMs),
    ).all { it }

    private fun counted(row: PerfRow, key: String): Long = row.fields[key] ?: 0L
}

/** Which attribution a filter asks for: an exact model, account or session, or the requests nothing attributed. */
internal data class TurnsAttribution(
    val model: String? = null,
    val account: String? = null,
    val session: String? = null,
    /** The sessions of the project a request asked for: a row outside them is left out. */
    val sessions: ProjectSessionTags? = null,
    /** Set when a request asks for a group no session tag names: the requests no project holds, or the Compare sends. */
    val group: ProjectGroup? = null,
    val unattributed: Unattributed? = null,
    /** How this head's recorded account values read: [account] is asked by ref (labels only). */
    val reading: AccountReading = AccountReading(HeadAccountNames { null }),
) {
    /** Whether [row] is the model, account and session asked, each one asked only when set. */
    fun asks(row: PerfRow): Boolean = listOf(
        model == null || row.facts.model == model,
        account == null || reading.matches(row.facts.account, account),
        session == null || row.facts.session == session,
        sessions == null || row.facts.session in sessions,
        group != ProjectGroup.CompareSends || row.fields[PerfKeys.COMPARE] == 1L,
    ).all { it }
}

/** What one request asked of the window's rows. A null field asks nothing; [local] false leaves out the steps splice
 *  answered itself, which are not model requests; [compact] true asks for the compactions and false for every request
 *  that was not one, a row that never carried the field included. */
internal data class TurnsFilter(
    val from: Long? = null,
    val until: Long? = null,
    val outcome: String? = null,
    val attribution: TurnsAttribution = TurnsAttribution(),
    val local: Boolean = true,
    val compact: Boolean? = null,
    val waits: TurnsWaits = TurnsWaits(),
) {
    fun matches(row: PerfRow): Boolean = listOf(
        from == null || row.ts >= from,
        until == null || row.ts < until,
        outcomeMatches(row.outcome),
        attribution.asks(row),
        inNoProject(row),
        attributionMatches(row),
        local || row.fields[PerfKeys.LOCAL_STEP] != 1L,
        compact == null || (row.facts.compact == true) == compact,
        waits.matches(row),
    ).all { it }

    /** This filter reading [names]'s refs, for the head whose rows it is run over. */
    fun reading(
        names: HeadAccountNames,
    ): TurnsFilter = copy(attribution = attribution.copy(reading = AccountReading(names)))

    /** This filter narrowed to the project [id], or as it was when none is asked; an id nothing holds matches no row.
     *  [NO_PROJECT] narrows to the requests no project holds, the ones a row prints as `project: null`. */
    fun inProject(id: String?, tags: ProjectTags): TurnsFilter = when (id) {
        null -> this
        NO_PROJECT -> copy(attribution = attribution.copy(group = ProjectGroup.NoProject(tags)))
        COMPARE_SENDS -> copy(attribution = attribution.copy(group = ProjectGroup.CompareSends))
        else -> copy(attribution = attribution.copy(sessions = ProjectSessionTags(id, tags)))
    }

    // A Compare send has no session and is no project's work: it is never "no project" (its own group names it).
    private fun inNoProject(row: PerfRow): Boolean = (attribution.group as? ProjectGroup.NoProject)?.tags?.let { tags ->
        row.fields[PerfKeys.COMPARE] != 1L && row.facts.session?.let(tags::of) == null
    } ?: true

    private fun outcomeMatches(tag: String): Boolean = when (outcome) {
        null -> true
        FAILED -> OutcomeTags.isFailed(tag)
        STOPPED -> OutcomeTags.isStopped(tag)
        // one reason a person reads can be several tags (Rate limited is three), so a comma list matches any of them
        else -> tag in outcome.split(',')
    }

    private fun attributionMatches(row: PerfRow): Boolean = when (attribution.unattributed) {
        null -> true
        Unattributed.MODEL -> row.facts.model == null
        Unattributed.ACCOUNT -> row.facts.account == null
    }
}

/** A request's filter, or the sentence naming the parameter it could not read. */
internal sealed class TurnsFilterRead {
    data class Read(val filter: TurnsFilter) : TurnsFilterRead()

    data class Refused(val message: String) : TurnsFilterRead()
}

/** Reads the filter parameters of one request. A value spelled wrong is REFUSED by name, never
 *  ignored: ignoring it would answer the unfiltered window while looking exactly like the filtered one. */
internal class TurnsFilterReader {
    operator fun invoke(params: Parameters): TurnsFilterRead {
        val fromText = params["from"]
        val from = fromText?.toLongOrNull()?.takeIf { it >= 0 }
        val untilText = params["until"]
        val until = untilText?.toLongOrNull()?.takeIf { it >= 0 }
        val unattributedText = params["unattributed"]
        val unattributed = Unattributed.entries.firstOrNull { it.wire == unattributedText }
        val testText = params["test"]
        val test = TurnsTest.entries.firstOrNull { it.wire == testText }
        val localText = params["local"]
        val compactText = params["compact"]
        val problem = listOfNotNull(
            "from must be a non-negative epoch-ms instant, got '$fromText'".takeIf { fromText != null && from == null },
            "until must be a non-negative epoch-ms instant, got '$untilText'"
                .takeIf { untilText != null && until == null },
            "unattributed must be model or account, got '$unattributedText'"
                .takeIf { unattributedText != null && unattributed == null },
            "test must be one of ${TurnsTest.entries.joinToString { it.wire }}, got '$testText'"
                .takeIf { testText != null && test == null },
            "local must be 0 or 1, got '$localText'".takeIf { localText != null && switch(localText) == null },
            "compact must be 0 or 1, got '$compactText'".takeIf { compactText != null && switch(compactText) == null },
            waitProblem(params),
        ).firstOrNull()
        val filter = TurnsFilter(
            from = from,
            until = until,
            outcome = given(params["outcome"]),
            attribution = TurnsAttribution(
                model = given(params["model"]),
                account = given(params["account"]),
                session = given(params["session"]),
                unattributed = unattributed,
            ),
            local = switch(localText) ?: true,
            compact = switch(compactText),
            waits = TurnsWaits(
                silenceMs = floor(params["silence_ms"]),
                queuedMs = floor(params["queued_ms"]),
                resumed = switch(params["resumed"]),
                startedOver = switch(params["started_over"]),
                test = test,
            ),
        )
        return if (problem == null) TurnsFilterRead.Read(filter) else TurnsFilterRead.Refused(problem)
    }

    /** The first wait parameter spelled wrong, named, or null when they all read. Its own function so the reader's
     *  one entry point stays the list of refusals it already is. */
    private fun waitProblem(params: Parameters): String? = listOfNotNull(
        floorProblem(params, "silence_ms"),
        floorProblem(params, "queued_ms"),
        switchProblem(params, "resumed"),
        switchProblem(params, "started_over"),
    ).firstOrNull()

    /** The sentence naming [name] when it is given as something other than a floor in milliseconds. */
    private fun floorProblem(params: Parameters, name: String): String? {
        val text = params[name] ?: return null
        return "$name must be a non-negative whole number of milliseconds, got '$text'".takeIf { floor(text) == null }
    }

    /** The sentence naming [name] when it is given as something other than a 0-or-1 switch. */
    private fun switchProblem(params: Parameters, name: String): String? {
        val text = params[name] ?: return null
        return "$name must be 0 or 1, got '$text'".takeIf { switch(text) == null }
    }

    /** A floor in milliseconds, or null when it is absent or is not a whole number at or above zero. */
    private fun floor(text: String?): Long? = text?.toLongOrNull()?.takeIf { it >= 0 }

    /** A 0-or-1 switch as the boolean it names, or null when it is absent or spelled any other way. */
    private fun switch(text: String?): Boolean? = when (text) {
        "1", "true" -> true
        "0", "false" -> false
        else -> null
    }

    /** A parameter given empty asks nothing, the same as one left out. */
    private fun given(value: String?): String? = value?.takeIf { it.isNotEmpty() }
}

/** A project group a request can ask for that no session tag names (`?project=none`, `?project=compare`). */
internal sealed class ProjectGroup {
    /** Leaves out every request that ran in a project: what is left carries no project. */
    data class NoProject(val tags: ProjectTags) : ProjectGroup()

    /** Keeps only the Compare models sends, which belong to no project and have their own group. */
    data object CompareSends : ProjectGroup()
}

/** Every session tag of the project [id], asked of [tags] the first time a row needs them: a request that reads no
 *  row never asks the session registry. */
internal class ProjectSessionTags(id: String, tags: ProjectTags) {
    private val held by lazy { tags.tagsOf(id) }

    /** Reads the tags now, so no row lock is held while they are read. */
    fun take() {
        held
    }

    operator fun contains(session: String?): Boolean = session in held
}
