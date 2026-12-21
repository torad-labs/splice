package splice.usage.observability

import splice.core.perf.observation.PerfIdentity
import splice.observability.profile.ProfileManager
import splice.storage.config.StatePaths
import splice.usage.perf.RequestProjects
import splice.usage.perf.objectives.PerfObjectiveStore
import splice.usage.perf.query.PerfQueryService

/** Operator queries, objective settings and explicit profiles share the daemon's existing sources and identity. */
public class PerfInspection(paths: StatePaths, identity: PerfIdentity, sources: PerfLiveSources) : AutoCloseable {
    public val objectives: PerfObjectiveStore = PerfObjectiveStore(paths.perfObjectivesFile).also {
        sources.objectives = it
    }
    public var projects: RequestProjects? = null
    public val query: PerfQueryService =
        PerfQueryService(sources, RequestProjects { projects?.invoke() ?: EmptyPerfProjects })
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
