// NEW: Oct 12, 2026 — what a removal reads about a command: who is on it now, and how much history it leaves in place.
package splice.app.head

import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import splice.app.control.ManagedHead
import splice.app.control.SessionHeadAdapter
import splice.core.util.Cancellables
import splice.core.util.HandledFailures
import splice.core.util.SafeFailureText
import splice.sessions.registry.SessionAvailability
import splice.sessions.registry.SessionRecord
import splice.sessions.registry.SessionSource
import splice.storage.config.StatePaths
import splice.usage.sources.PerfSourceFiles
import java.nio.file.Files
import java.nio.file.Path
import kotlin.io.path.extension

/** The session registry, read when asked: it is wired after the control plane exists. */
internal fun interface RegisteredSessions {
    operator fun invoke(): SessionSource?
}

/** How much of a command's history stays: null when it could not be read at all, and [unread] says why it is short. */
internal data class KeptCount(val count: Int?, val unread: String? = null)

// why: transcripts/<project>/<session>.jsonl, counted from the transcripts' own folder.
private const val PROJECT_FILES = 2

internal class HeadRemovalFacts(
    private val statePaths: StatePaths,
    heads: Map<String, ManagedHead>,
    private val sessions: RegisteredSessions,
) {
    private val roots = SessionHeadAdapter.adapt(heads)

    /** The folder the command's sessions wrote under, which a retired record keeps readable. */
    fun transcriptRoot(key: String): Path? = roots[key]?.transcriptRoot

    /** Every session whose process still runs on [key], heard from lately or not (a STALE one is alive and quiet),
     *  which removing the head, and retiring its command (gw-retire), refuse on. */
    fun runningOn(key: String): List<SessionRecord> = sessions()?.read().orEmpty()
        .filter { it.head == key && it.availability != SessionAvailability.GONE }

    fun sessionList(records: List<SessionRecord>) = buildJsonArray {
        records.forEach { record ->
            add(
                buildJsonObject {
                    put("id", record.sessionId)
                    put("name", record.name)
                },
            )
        }
    }

    /** The requests recorded for the command; a file that could not be read leaves the count short, and says so. */
    fun requestsOf(key: String): KeptCount = Cancellables.runCatchingCancellable {
        PerfSourceFiles(statePaths).rowsFor(key).window(0).let { KeptCount(it.rows.size, it.readError) }
    }.getOrElse { unread("head_removal.count_requests", it) }

    /** The sessions whose transcripts the command wrote, which stay readable from Sessions. A project's folder holds
     *  one file for each; what lies deeper is a session's own subagents. */
    fun sessionsOf(key: String): KeptCount {
        val root = transcriptRoot(key)?.takeIf(Files::isDirectory) ?: return KeptCount(0)
        return Cancellables.runCatchingCancellable {
            Files.walk(root, PROJECT_FILES).use { walk -> walk.filter { it.extension == "jsonl" }.count().toInt() }
        }.fold(
            onSuccess = { KeptCount(it) },
            onFailure = { unread("head_removal.count_sessions", it) },
        )
    }

    private fun unread(site: String, failure: Throwable): KeptCount {
        HandledFailures.record(site, failure)
        return KeptCount(null, SafeFailureText.render(failure))
    }
}
