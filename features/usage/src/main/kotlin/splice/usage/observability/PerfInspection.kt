package splice.usage.observability

import splice.core.perf.observation.PerfIdentity
import splice.observability.profile.ProfileManager
import splice.storage.config.StatePaths
import splice.usage.perf.HeadAccountNames
import splice.usage.perf.NoProjectTags
import splice.usage.perf.RequestProjects
import splice.usage.perf.objectives.PerfObjectiveStore
import splice.usage.perf.query.PerfQueryService
import splice.usage.perf.query.PerfQuerySources

/** Reads the published roster only; a stale or absent snapshot is not an alias match. */
public fun interface PerfAccountNames {
    public fun forHead(head: String): HeadAccountNames?
}

/** Both snapshots are read at query time; never perform a roster refresh while interpreting a row. */
public data class PerfAttribution(
    internal val projects: RequestProjects = RequestProjects { NoProjectTags },
    internal val names: PerfAccountNames = PerfAccountNames { null },
)

/** Operator queries, objective settings and explicit profiles share the daemon's existing sources and identity. */
public class PerfInspection internal constructor(
    paths: StatePaths,
    identity: PerfIdentity,
    sources: PerfQuerySources,
    projects: RequestProjects,
    public val objectives: PerfObjectiveStore,
) : AutoCloseable {
    public val query: PerfQueryService = PerfQueryService(sources, projects)
    public val profiles: ProfileManager = ProfileManager(
        paths.perfProfilesDir,
        identity.copy(configRevision = "unknown:effective_configuration_requires_intervals"),
        PerfNativeProfiler.installed(),
    )

    /** Stop captures before alert/delivery readers; outstanding downloads retain their original archive ownership. */
    public fun stopProfiles() { profiles.close() }

    /** Objective state remains available to alert/delivery readers until the app has closed them and exports. */
    override fun close() {
        query.close()
        objectives.close()
    }
}
