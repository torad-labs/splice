// NEW: desktop-door (docs/specs/desktop-door.md, decisions 1 and 2); gateway-no-heads. Which provider a model named at
// the door runs on.
//
// A selector, `claude-<provider>--<model id>` or an old one the gateway reads as it (SelectorAliases), runs on the
// provider that serves it, even after a model switch. A named model in the door's picker does too. A tier (such as a
// subagent's "haiku") runs on the session's current provider or the default model of the caller (`splice desktop on`'s
// for Desktop, `splice claude door`'s for the terminal), and Claude Code's small tier, its side calls, runs the model that
// provider names for it, when it names one. Any other model has no route, and the door refuses it.
//
// The terminal's `claude` runs the model a request names (DoorCaller.runsNamedModels). On Nov 17, 2026 seats launched
// with `claude --model claude-opus-5-5` on the door ran on the lane's default model, a Grok, for an hour with nothing
// said; the rule since: a named model runs on the provider that serves it, or is refused by name, and the default never
// stands in for it. Claude Code's start-up probe and its small-tier calls with no served model can still use the
// caller's defaults. A provider whose `model_slots` maps a tier (opus, sonnet, haiku, fable) serves a bare Claude id of
// that tier as the model it names, on the session's provider or the caller's default one: the person told it to.
//
// A session a provider's own command started (`claude-grok`, a door command) is on that provider until it names another.
// Its own calls (a subagent's, an auto-mode review, a small-tier call that offers no tool) never leave the session's
// provider, not even for a Claude model another provider serves: until Dec 29, 2026 a subagent that asked for haiku in
// a `claudex` session ran on Anthropic. With that provider out of the door they are refused.
package splice.desktop

import splice.client.models.AnthropicTiers
import splice.core.model.ModelTierSuffix
import splice.core.util.LruSizing
import splice.desktop.catalog.DesktopLineup
import splice.desktop.catalog.DoorModel

/** Where a door turn runs: its provider, the ID that provider runs it as, and the one canonical door model ID. */
internal data class DoorRoute(
    public val provider: DoorProvider,
    public val upstream: String,
    public val canonicalId: String? = null,
    /** Only an explicit selector or a served picker model can change the session's provider. */
    val selectsProvider: Boolean = false,
) {
    /** The model the turn's client is told it runs, as its body asks for the provider's own id: the canonical door
     *  id, with the `[1m]` hint [ask] named it by, which ClientWindowWitness reads and transcript replies drop. */
    fun askedModel(ask: DoorAsk): String = canonicalId?.let { canonical ->
        if (ModelTierSuffix.isOneMillion(ask.model)) "$canonical[1m]" else canonical
    } ?: ask.model
}

internal class DoorRouting {
    private val tiers = AnthropicTiers()

    private val sessions = SessionProviders()

    /** Resolve the request without switching the session. The door may still handle it locally. */
    public fun of(
        lineup: DesktopLineup,
        ask: DoorAsk,
        default: String?,
        named: Boolean,
        caller: RouteOwner? = null,
    ): DoorRoute? {
        val (provider, model) = lineup.find(ask.model)
            ?: return tiered(lineup, ask, default, named, caller)
        return selected(lineup, provider, model.upstream)
    }

    /** The admitting door calls this only for a main send after local handling has declined it. */
    fun remember(caller: RouteOwner?, ask: DoorAsk, route: DoorRoute) {
        if (!route.selectsProvider) return
        val session = ask.session ?: return
        sessions.put(CallerSession(caller, session), route.provider.key)
    }

    private fun selected(lineup: DesktopLineup, provider: DoorProvider, upstream: String): DoorRoute =
        DoorRoute(provider, upstream, lineup.canonicalOf(provider, upstream), selectsProvider = true)

    /** An Anthropic ID's tier: run on the session's provider as that provider runs the tier, or else as the default
     *  model, its provider's model for the small tier when it names one. With the default model no longer in the door,
     *  the first provider runs the tier. With [named], only Claude Code's own calls run as the default model; any other
     *  runs the very model it names, where a provider serves it. */
    private fun tiered(
        lineup: DesktopLineup,
        ask: DoorAsk,
        default: String?,
        named: Boolean,
        caller: RouteOwner?,
    ): DoorRoute? {
        val base = ModelTierSuffix.strip(ask.model)
        val tier = tiers.tierOf(base) ?: return null
        val native = tiers.modelOf(base)
        val held = heldProvider(lineup, ask, caller)
        if (ownCall(ask, tier)) return held?.let { onHeld(lineup, it, native, tier) }
        val picked = named && !ask.probe
        // A named model of Anthropic's a provider serves exactly runs there, as it always did. A bare Claude id no
        // provider serves is refused by name (Nov 17). Claude Code's own tier alias (`anthropic.<model>`) and its
        // auto-mode security review are not user-chosen models: when no available Anthropic provider serves the exact
        // Claude ID, they fall back to the session's provider (using its tier slot or pinned model) or caller default.
        // Claude Code's one-token check runs there too: it sends the same check before a model switch and refuses the
        // switch when the check fails, so the check must be answered by the provider the turn will run on. Sent to
        // the session's old provider instead, a switch to a Claude model failed whenever that provider's tier slot
        // named a model it had stopped serving. With no provider serving the model, the check still runs the default.
        val exact = native?.takeIf { named || ask.autoModeReview }?.let { served(lineup, ask, it) }
        val decided = Tier(tier, native, default, picked)
        return routeOf(lineup, ask, decided, exact, held)
    }

    /** Whether [ask] is one of a launched session's own calls, which stay on its provider. */
    private fun ownCall(ask: DoorAsk, tier: String): Boolean =
        ask.launched != null && (ask.subagent || ask.autoModeReview || (tier == SMALL_TIER && ask.toolless))

    /** Where [decided] runs: the exact model a provider serves, nothing for a bare Claude id no provider serves, the
     *  session's provider for its own tier alias or auto-mode review, else the default. */
    private fun routeOf(
        lineup: DesktopLineup,
        ask: DoorAsk,
        decided: Tier,
        exact: DoorRoute?,
        held: DoorProvider?,
    ): DoorRoute? = when {
        exact != null -> exact
        // Claude Code's own tier alias and auto-mode review follow the held provider, or the caller's default.
        ask.model.startsWith(ANTHROPIC_ALIAS) || ask.autoModeReview -> fallbackRoute(lineup, decided, held)
        refused(decided, held ?: defaultProvider(lineup, decided.default)) -> null
        held != null -> onHeld(lineup, held, decided.native, decided.name)
        else -> sideCall(lineup, decided)
    }

    private fun fallbackRoute(lineup: DesktopLineup, decided: Tier, held: DoorProvider?): DoorRoute? {
        if (held == null) return defaulted(lineup, decided.name, decided.default)
        val dynamic = held.catalog.live().client.firstModel?.tiers.orEmpty()
        return onHeld(lineup, held, decided.native.takeUnless { decided.name in dynamic }, decided.name)
    }

    /** Whether a named model of Anthropic's, no provider serving it, is refused rather than run on the provider it
     *  would land on ([landing]: the session's, else the caller's default's). A provider whose `model_slots` names a
     *  model for the tier runs it as that model, the tier being what it was told to serve; one that names none would
     *  run its pinned model in the Claude model's place, which is what Nov 17 forbids. Claude Code's own tier alias
     *  (handled before this) and its small tier are not such models. */
    private fun refused(decided: Tier, landing: DoorProvider?): Boolean =
        decided.picked && decided.native != null && decided.name != SMALL_TIER && !maps(landing, decided.name)

    /** [tier] in a session on no provider: the default model, which only Claude Code's own calls, its small tier and a
     *  tier the default's provider maps run as when a model is named. */
    private fun sideCall(lineup: DesktopLineup, tier: Tier): DoorRoute? = when {
        !tier.picked || tier.name == SMALL_TIER || maps(defaultProvider(lineup, tier.default), tier.name) ->
            defaulted(lineup, tier.name, tier.default)
        else -> null
    }

    /** Whether [provider]'s `model_slots` names a model for [tier]. */
    private fun maps(provider: DoorProvider?, tier: String): Boolean = provider?.tiers?.get(tier) != null

    /** The provider of the caller's [default] selector, when it is still in the door. */
    private fun defaultProvider(lineup: DesktopLineup, default: String?): DoorProvider? =
        default?.let(lineup::findAny)?.first

    /** The provider [ask]'s session is on: the one of the last selector it named, else the one of the command that
     *  started it; null for a session on none, and while that provider is not in the door. */
    private fun heldProvider(lineup: DesktopLineup, ask: DoorAsk, caller: RouteOwner?): DoorProvider? {
        val key = ask.session?.let { sessions.get(CallerSession(caller, it)) } ?: ask.launched ?: return null
        return lineup.providers.firstOrNull { it.key == key }
    }

    /** [tier] on the [provider] the session is on: the very model it names where [provider] serves it, else the
     *  provider's model for the tier, else its pinned model. A provider with no tier for it ran its pinned model, which
     *  on one that declares none is the first model it lists: on Nov 17, 2026 every Opus turn of the door's sessions on
     *  the claude head ran as Fable 5, spent on every account, and was held for two days. */
    private fun onHeld(lineup: DesktopLineup, provider: DoorProvider, native: String?, tier: String): DoorRoute? {
        val exact = native?.let { id -> lineup.models.firstOrNull { it.provider == provider.key && names(it, id) } }
        val upstream = exact?.upstream ?: lineup.modelForTier(provider, tier) ?: return null
        return DoorRoute(provider, upstream, lineup.canonicalOf(provider, upstream))
    }

    /** A picker ID picks the same provider here that supplied it to discovery, even when another serves the ID.
     *  For an auto-mode review, providers currently at quota limit are skipped so the review falls back to the
     *  session's provider instead of failing on a spent Anthropic account. */
    private fun served(lineup: DesktopLineup, ask: DoorAsk, native: String): DoorRoute? {
        val row = lineup.picker.firstOrNull { names(it, native, ask.autoModeReview) }
            ?: lineup.models.firstOrNull { names(it, native, ask.autoModeReview) }
            ?: return null
        return lineup.providers
            .firstOrNull { it.key == row.provider && (!ask.autoModeReview || it.quotaFull() == null) }
            ?.let { selected(lineup, it, row.upstream) }
    }

    private fun names(row: DoorModel, native: String, skipFull: Boolean = false): Boolean =
        tiers.modelOf(ModelTierSuffix.strip(row.upstream)) == native && (!skipFull || row.full == null)

    /** [tier] in a session that named no selector: the default's provider's model for [tier] when its `model_slots`
     *  names one, else the default model; the first provider's model for [tier] when the default is out of the door. */
    private fun defaulted(lineup: DesktopLineup, tier: String, default: String?): DoorRoute? {
        if (lineup.offReason(default) != null) return null
        val chosen = default?.let(lineup::findAny)
        val provider = chosen?.first ?: lineup.providers.firstOrNull() ?: return null
        val upstream = lineup.modelForTier(provider, tier, fallback = chosen?.second?.upstream) ?: return null
        return DoorRoute(provider, upstream, lineup.canonicalOf(provider, upstream))
    }
}

/** A tier a request names: its [name], the Claude model it stands for ([native]), the caller's [default] selector and
 *  whether the request named a model of the picker ([picked]). */
private data class Tier(val name: String, val native: String?, val default: String?, val picked: Boolean)

// Claude Code's tier for its side calls (titles, summaries), which a provider may map to a smaller model of its own.
private const val SMALL_TIER = "haiku"

// The namespace Claude Code writes before a tier alias it asks for itself (`anthropic.claude-opus-5-5`).
private const val ANTHROPIC_ALIAS = "anthropic."

/** Local callers have independent keys, even when both log under the same door name. A team member
 * is identified by the authenticated listener, never by a client-supplied session header. */
internal sealed interface RouteOwner {
    class Local : RouteOwner
    data class Member(val person: String) : RouteOwner
}

private data class CallerSession(val caller: RouteOwner?, val session: String)

/** Each session's provider: the one of the last selector it named, for the tiers it asks for later. The session heard
 *  from longest ago goes first. */
private class SessionProviders {
    private val providers = object : LinkedHashMap<CallerSession, String>(INITIAL, LruSizing.LOAD_FACTOR, ORDER) {
        override fun removeEldestEntry(eldest: MutableMap.MutableEntry<CallerSession, String>?): Boolean =
            size > SESSIONS_KEPT
    }

    fun put(session: CallerSession, provider: String) = synchronized(providers) { providers[session] = provider }

    fun get(session: CallerSession): String? = synchronized(providers) { providers[session] }
}

// why: a few thousand Code tab sessions is more than a person opens between two daemon restarts.
private const val SESSIONS_KEPT = 4_096

// The JDK's own starting size: the map is bounded by its eviction rule, not its capacity.
private const val INITIAL = LruSizing.INITIAL_CAPACITY

// A map in access order, so the session heard from longest ago is the eldest.
private const val ORDER = true
