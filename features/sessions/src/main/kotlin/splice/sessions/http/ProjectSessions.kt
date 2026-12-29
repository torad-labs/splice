// NEW: V4-363 keeps project sessions consistent with durable Sessions history and the git resolver.
package splice.sessions.http

import splice.core.session.transcript.SessionHistoryRoot
import splice.core.session.transcript.SessionHistorySource
import splice.core.session.transcript.SessionTranscriptViewEnabled
import splice.sessions.registry.SessionListing
import splice.sessions.registry.SessionRecord
import splice.sessions.registry.SessionSource

/** A transcript-only session stays visible after its registration exits; paging is for the UI. */
public class ProjectSessions(
    private val registry: SessionSource,
    private val history: SessionHistorySource,
    private val roots: List<SessionHistoryRoot>,
    private val viewEnabled: SessionTranscriptViewEnabled = SessionTranscriptViewEnabled { true },
) : SessionSource {
    private val join = SessionJoin()

    override fun read(): List<SessionRecord> = list().sessions

    override fun list(): SessionListing {
        val live = registry.list()
        if (!viewEnabled()) return live
        val joined = join.items(history.scan(roots).sessions, live.sessions).map { it.record }
        return SessionListing(live.sessions.filter { it.sessionId == null } + joined, live.error)
    }
}
