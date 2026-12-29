package splice.sessions.http

import splice.core.session.transcript.SentTexts
import splice.core.session.transcript.SessionTranscripts
import splice.core.session.transcript.TranscriptLookup
import java.nio.file.Path

/** What a session card reads of a conversation, its newest messages and its moves, which each test supplies. A card
 *  never opens a page, and no sent text is found. */
internal abstract class CardTranscripts : SessionTranscripts {
    override fun page(
        sessionId: String,
        roots: List<Path>,
        cursor: String?,
        limit: Int,
        cwd: String?,
    ): TranscriptLookup = error("a card never pages")

    override fun sentTexts(sessionId: String, roots: List<Path>, ids: Set<String>): SentTexts =
        SentTexts(null, emptyMap(), ids)
}
