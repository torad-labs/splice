package splice.mods.sessions

import splice.sessions.http.SessionLabelsOf
import splice.sessions.registry.SessionAvailability
import splice.sessions.registry.SessionRecord

/** Supplies the active launch registry once wired, breaking the mods <-> sessions init cycle. */
public fun interface ModLaunchesSource {
    public operator fun invoke(): ModLaunches?
}

/** Finds launch labels for registry rows, which do not carry launch metadata themselves. */
public class SessionLabels(private val launches: ModLaunchesSource) : SessionLabelsOf {
    override fun labelsOf(record: SessionRecord): Map<String, String> {
        val pid = record.process.pid.takeUnless { record.availability == SessionAvailability.GONE }
        return launches()?.forRecord(record.sessionId, pid)?.settings?.labels.orEmpty()
    }

    override fun forRecords(records: List<SessionRecord>): SessionLabelsOf {
        val labels = records.associateWith(::labelsOf)
        return SessionLabelsOf { labels[it].orEmpty() }
    }
}
