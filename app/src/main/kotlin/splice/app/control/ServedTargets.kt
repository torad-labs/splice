// NEW: control-acts-by-provider (Nov 30, 2026). Heads are not supported any more: every turn runs through the gateway
// on its provider's runtime, and a provider can be served with no head at all. Every act the control plane offers found
// its target only among the heads, so a provider with no head answered 404 "unknown head" to sign-in, its accounts,
// stopping a running turn, its trace and its logs. The resolver reads these too (HeadResolver), so every route that
// names its target by key reaches the runtime that serves the provider.
package splice.app.control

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
