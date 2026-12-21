package splice.mods.sessions

import splice.core.util.HandledFailures
import splice.sessions.registry.ServedLaunchRows
import splice.sessions.registry.SessionAvailability
import splice.sessions.registry.SessionClient
import splice.sessions.registry.SessionProcess
import splice.sessions.registry.SessionRecord
import splice.sessions.registry.SessionRoute
import splice.sessions.registry.SessionStatus
import java.time.Instant
import java.time.format.DateTimeParseException

public class HeadlessSessionRows(private val launches: ModLaunchesSource) : ServedLaunchRows {
    override fun rows(): List<SessionRecord> {
        val current = launches()?.servingLaunches().orEmpty()
        val processes = HashMap<String, SessionAvailability>()
        return current.flatMap { (id, owners) ->
            owners.map { record ->
                val availability = processes.getOrPut(record.launch.owner) {
                    if (record.isAlive()) SessionAvailability.LIVE else SessionAvailability.GONE
                }
                row(id, record, availability)
            }
        }
    }

    private fun row(id: String, record: StoredModLaunch, availability: SessionAvailability): SessionRecord {
        val launch = record.launch
        return SessionRecord(
            sessionId = id,
            name = null,
            status = SessionStatus(),
            route = SessionRoute.Unknown,
            availability = availability,
            process = SessionProcess(launch.pid, launch.cwd, startedAt(record), record.recordedAt, null),
            client = SessionClient(kind = "headless", version = null, launchLabels = launch.settings.labels),
        )
    }

    private fun startedAt(record: StoredModLaunch): Long? = try {
        record.processStart?.let { Instant.parse(it).toEpochMilli() }
    } catch (failure: DateTimeParseException) {
        HandledFailures.record("mods.headless_sessions.parse_start", failure)
        null
    }
}
