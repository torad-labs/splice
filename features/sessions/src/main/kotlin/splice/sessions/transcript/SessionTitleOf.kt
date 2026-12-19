package splice.sessions.transcript

import splice.sessions.registry.SessionRecord

/** What a session with no name of its own is called: the first line of its first message, or null when it has a name, the
 *  view is off, or no message of the person's is readable. The one answer session rows and request rows share. */
public fun interface SessionTitleOf {
    public operator fun invoke(record: SessionRecord): String?
}
