// NEW: compose `splice perf` with the perf files and the terminal (LAYOUT-01). The verb moved to
// features/usage; each head's rows come from the same PerfRowsFileSource the daemon's /api/perf reads,
// which is why the CLI and the API print one set of numbers.
package splice.app

import splice.core.terminal.TerminalOutput
import splice.core.topology.gateway.BooksKeys
import splice.topology.TopologyLoader
import splice.topology.TopologyStatePaths
import splice.usage.perf.HeadPerfRows
import splice.usage.perf.PerfCommand
import splice.usage.sources.PerfSourceFiles

internal object PerfWiring {
    fun run(args: List<String>, env: splice.core.util.EnvReader): Boolean {
        var source: splice.usage.observability.PerfOfflineSources? = null
        return try {
            command().perf(
                args,
                env,
                splice.usage.perf.query.HeadPerfQuery { reader ->
                    val topology = TopologyLoader.read(TopologyLoader.configPath(reader))
                    val keys = BooksKeys(topology).read()
                    val offline = splice.usage.observability.PerfOfflineSources(
                        TopologyStatePaths(reader).of(topology),
                        keys,
                    )
                    source = offline
                    splice.usage.perf.query.PerfQueryService(offline)
                },
                splice.usage.perf.query.PerfProfilesCommand(
                    splice.usage.observability.PerfRemoteProfiles(env, TerminalOutput(System.err::println)),
                ),
            )
        } finally {
            source?.close()
        }
    }

    fun command(): PerfCommand = PerfCommand(
        output = TerminalOutput(::println),
        errors = TerminalOutput(System.err::println),
        rows = HeadPerfRows { head, env ->
            val paths = TopologyStatePaths(env).current()
            PerfSourceFiles(paths).rowsFor(head)
        },
    )
}
