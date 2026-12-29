// The status line's heads. A head's launch names its own key (or command) in its status-line command, while its
// session runs on the Splice gateway, whose turns run on the head's provider and are booked under the provider's key
// (GatewayBooks). So a line is the head's by name and thresholds, and reads what its session's turns left where they
// ran.
package splice.app.control

import splice.app.control.api.HeadResolver
import splice.core.auth.CLIENT_AUTH_KIND
import splice.core.head.HeldSayings
import splice.usage.UsageHead
import splice.usage.UsageHeadLookup
import splice.usage.UsageHeadSinks
import splice.usage.UsageHeadStatusline
import splice.usage.UsageHeadWarn
import splice.usage.sources.PerfStatsSource

internal class StatuslineHeads(
    private val resolver: HeadResolver,
    private val ports: UsageMountPorts,
) : UsageHeadLookup {
    private val served = UsageHeadAdapter.consoleBooks(ports)

    override fun byName(name: String): List<UsageHead> = forSession(name, null)

    override fun forSession(name: String, session: String?): List<UsageHead> {
        val books = served()
        return resolver.headByName(name).map { head ->
            val held = held(head, books)
            providerOf(head, books)?.takeUnless { ranOnHead(session, head, it) }?.let { onGateway(head, it, held) }
                ?: onHead(head, held)
        }
    }

    /** The books [head]'s gateway turns are written into, null where the head keeps the very same ones. */
    private fun providerOf(head: ManagedHead, books: List<GatewayBooks>): GatewayBooks? {
        val provider = ports.declaredHeads?.invoke()?.get(head.head.key)?.provider
        return books.firstOrNull { it.provider == provider }?.takeIf { it.sources.perf !== head.sources.perf }
    }

    /** Whether [session]'s newest turn came to the head's own port, as a command shared with another machine sends it,
     *  rather than to the gateway. */
    private fun ranOnHead(session: String?, head: ManagedHead, provider: GatewayBooks): Boolean {
        val own = newestTurn(session, head.sources) ?: return false
        return own > (newestTurn(session, provider.sources) ?: 0L)
    }

    private fun newestTurn(session: String?, sources: HeadSources): Long? =
        session?.let { (sources.perf as? PerfStatsSource)?.sessionEndings?.endingFor(it)?.ts }

    /** Every turn waiting on [head] or on any provider the gateway serves: a session's model may be any provider's. */
    private fun held(head: ManagedHead, books: List<GatewayBooks>): HeldSayings {
        val running = (books.mapNotNull { it.runtime?.head } + head.head).distinct()
        return HeldSayings { running.flatMap { it.heldSayings?.now().orEmpty() } }
    }

    private fun onHead(head: ManagedHead, held: HeldSayings): UsageHead = UsageHead(
        key = head.head.key,
        label = head.head.label,
        usage = head.sources.usage,
        warn = head.usageWarning.read().let { UsageHeadWarn(it.warnPct, it.warnTokens5h) },
        sinks = UsageHeadSinks(perf = head.sources.perf, accountPool = head.authSurface.accountPool),
        statusline = UsageHeadStatusline(head.statusline.catalog, head.statusline.clientWindows, held),
        anthropicUpstream = head.authSurface.authKind == CLIENT_AUTH_KIND,
    )

    private fun onGateway(head: ManagedHead, provider: GatewayBooks, held: HeldSayings): UsageHead =
        onHead(head, held).copy(
            usage = provider.sources.usage,
            sinks = UsageHeadSinks(perf = provider.sources.perf, accountPool = provider.accounts),
            statusline = UsageHeadStatusline(provider.billing.catalog, provider.clientWindows, held),
        )
}
