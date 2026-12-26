// NEW: gateway-no-heads. A provider the gateway serves, as the gateway reads it: what its lineup, routing and pickers
// ask of a provider, and the two calls that run a turn on it. Read from the provider alone (its config, its credential,
// its roster), never from a head block, so a splice.toml with no [heads.*] lists and serves every provider. The gateway
// depends on this and nothing behind it; the provider's runtime, books and credential owner are the implementation's.
package splice.app.provider

import splice.app.control.GatewayBooks
import splice.app.control.ManagedHead
import splice.desktop.DoorProvider
import splice.desktop.DoorProviders

internal interface ServedProvider : DoorProvider {
    /** The books its turns are written into, as the control plane's usage, perf, economics and live-turn readers read
     *  them (GatewayBooks); null for a provider whose turns run elsewhere and keep none of splice's. */
    val books: GatewayBooks? get() = null

    /** What the control plane's acts reach when they name this provider (sign-in, its accounts, its live turns and their
     *  stop, its trace, wire, capture and logs): the runtime that carries its turns, keyed by [booksKey], and the config
     *  layer it reads. Null for a provider whose turns run elsewhere, which splice holds nothing of to act on. */
    val target: ServedTarget? get() = null
}

/** The providers the gateway serves now, read when asked and never copied. */
internal fun interface ServingProviders : DoorProviders {
    override operator fun invoke(): List<ServedProvider>
}

/** What an act reaches for one provider the gateway serves: [managed], the record of the runtime that carries its
 *  turns, keyed by the key its books are kept under (BooksKeys), which is the provider's own key in splice.toml unless
 *  a head of that name serves another provider; [configLayer], the config layer that runtime reads
 *  (`providers.<name>`), where a head reads its own key's; and [command], the name a person types for it where that is
 *  not its key: `claude` for the provider that forwards Claude Code's login, the name `splice login` and the console
 *  reach it by. A name reaches a head's command before it reaches this one. */
internal data class ServedTarget(val managed: ManagedHead, val configLayer: String, val command: String? = null)

/** The providers the gateway serves, read at call time: they serve once the door opens, after the heads. */
internal fun interface ServedTargets {
    operator fun invoke(): List<ServedTarget>
}
