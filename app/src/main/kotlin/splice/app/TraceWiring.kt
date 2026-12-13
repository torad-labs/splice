// NEW: compose `splice trace` with the application's topology read and the two terminal streams
// (LAYOUT-01): the verb lives beside the TraceStore in features/turns and reaches neither the topology
// loader nor System.out itself.
package splice.app

import splice.core.storage.DayFileStores
import splice.core.terminal.TerminalOutput
import splice.core.topology.gateway.BooksKeys
import splice.core.util.EnvReader
import splice.head.trace.TraceCommand
import splice.head.trace.TraceDirSource
import splice.head.trace.TraceHeadSource
import splice.head.trace.TraceHeads
import splice.topology.TopologyLoader
import splice.topology.TopologyStatePaths
import java.io.IOException
import java.nio.file.Files

internal object TraceWiring {
    fun run(args: List<String>): Boolean = TraceCommand(
        output = TerminalOutput(::println),
        errors = TerminalOutput(System.err::println),
        heads = TopologyTraceHeads(),
        traceDirs = TraceDirSource { env -> TopologyStatePaths(env).current().traceDir },
    ).trace(args, EnvReader(System::getenv))
}

/** The heads `splice trace` checks a head against: the configured topology's, with every provider the gateway serves
 *  under the key its books and trace are kept by (BooksKeys, the key its door turns are written under), or why it was
 *  unreadable. */
internal class TopologyTraceHeads : TraceHeadSource {
    override fun load(env: EnvReader): TraceHeads {
        val path = TopologyLoader.configPath(env)
        return try {
            val topology = TopologyLoader.parse(Files.readString(path))
            val keys = BooksKeys(topology)
            val retained = DayFileStores(TopologyStatePaths(env).of(topology).traceDir).owners(keys.traceKeys())
            val providers = topology.providers.keys.associateBy(keys::forProvider) +
                topology.providers.keys.associateBy { keys.traceForProvider(it, retained) }
            val redirects = topology.providers.keys.mapNotNull { provider ->
                val books = keys.forProvider(provider)
                val active = keys.traceForProvider(provider, retained)
                if (books !in topology.heads && active != books) books to active else null
            }.toMap()
            val detached = redirects.keys.associateBy { "heads.$it" }
            TraceHeads.Configured(
                path.toString(),
                topology.heads.keys + detached.keys,
                providers - topology.heads.keys,
                redirects + detached,
            )
        } catch (unreadable: IOException) {
            TraceHeads.Unreadable(path.toString(), unreadable)
        }
    }
}
