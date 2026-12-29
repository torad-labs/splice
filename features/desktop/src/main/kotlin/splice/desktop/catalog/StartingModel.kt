// NEW: door-default (docs/specs/door-default.md, decision 4; desktop-door.md, decision 4). The model a session on the
// door starts on, and the rule that chose it, for both of the door's callers: the `--model` named now, or the one
// chosen the last time while the door still serves it, or the pinned model of the first provider in the door. The
// terminal's `claude` adds one step before the last, the pinned model of the first provider in its picker (a signed-in
// account's), so a session starts on a model the person can see in /model. And the refusal of a `--model` the door
// does not serve, which both `splice desktop on` and `splice claude door` answer with. Claude Desktop also runs the
// providers only it can (desktop-antigravity), so its own start and refusal read those too.
//
// CLAUDE'S OWN ACCOUNTS FIRST (Nov 18, 2026): in that step the provider that forwards the caller's Claude login goes
// first while its accounts are signed in, so a `claude` session leaves Claude's accounts only when none is in the door.
// The picker lists the other providers first, and a session started or restarted with no model named ran on another
// provider while Claude's accounts were added to splice. A Claude session changes provider only once Claude's own
// accounts are all out.
package splice.desktop.catalog

import splice.desktop.DoorProvider

/** The model chosen the last time, read at each ask; null when none was. */
internal fun interface LastChosenModel {
    public operator fun invoke(): String?
}

/** Which of the door's callers a session starts for. */
internal enum class StartingFor {
    /** Claude Desktop, which also runs the providers only it can. */
    DESKTOP,

    /** The terminal's `claude`, whose picker's first provider comes before the first provider in the door. */
    TERMINAL,
}

internal class StartingModel(
    private val kept: LastChosenModel,
    private val caller: StartingFor,
) {
    /** The model a session starts on in [lineup], under its one canonical id, and which rule chose it; null with no
     *  provider in the door. */
    public fun of(lineup: DesktopLineup, named: String? = null): Pair<String?, String> {
        val saved = kept()
        val choice = named ?: saved
        val unavailable = lineup.offReason(choice)
        if (unavailable != null) return choice to unavailable
        return available(lineup, named, saved)
    }

    private fun available(lineup: DesktopLineup, named: String?, saved: String?): Pair<String?, String> {
        val last = saved?.takeIf { serves(lineup, it) }
        val signedIn = lineup.providers.filter { it.usesLogin && it.picker != false }
            .let { found -> found.firstOrNull { it.forwardsClientAuth } ?: found.firstOrNull() }
            .takeIf { caller == StartingFor.TERMINAL }
        val first = first(lineup)
        val (raw, why) = when {
            named != null -> named to "the --model you named"
            last != null -> last to "the one chosen the last time"
            signedIn != null -> lineup.pinnedOf(signedIn).ifEmpty { null } to
                pinnedOf(signedIn, "picker, Claude's own accounts first")
            first != null -> lineup.pinnedOf(first).ifEmpty { null } to pinnedOf(first, "door")
            else -> null to "no provider is in the door"
        }
        return raw?.let(lineup::canonicalId) to why
    }

    private fun first(lineup: DesktopLineup): DoorProvider? = when (caller) {
        // One `/model` shows, where there is one.
        StartingFor.TERMINAL -> lineup.providers.firstOrNull { it.picker != false } ?: lineup.providers.firstOrNull()
        // A provider with no model to list, such as a local runtime that is down, is not where Desktop starts.
        StartingFor.DESKTOP -> {
            val listed = (lineup.models + lineup.desktopModels).mapTo(HashSet()) { it.provider }
            (lineup.providers + lineup.desktopOnly).firstOrNull { it.key in listed }
        }
    }

    /** Why `--model` [model] must change nothing: it is not in [lineup]. Null when it is, or none was named. */
    public fun refusal(lineup: DesktopLineup, model: String?): String? {
        if (model == null || serves(lineup, model)) return null
        lineup.offReason(model)?.let { return it }
        val catalog = DoorCatalog(lineup)
        val listed = when (caller) {
            StartingFor.DESKTOP -> catalog.desktop.joinToString { it.desktopId }
            StartingFor.TERMINAL -> catalog.picker().joinToString { it.model }
        }
        val serves = listed
            .ifEmpty { lineup.models.joinToString { lineup.canonicalId(it.model) } }
            .ifEmpty { "no model, with no provider in it" }
        return "--model $model is not in the door, which serves $serves"
    }

    private fun serves(lineup: DesktopLineup, model: String): Boolean = when (caller) {
        StartingFor.DESKTOP -> lineup.findInDesktop(model) != null
        StartingFor.TERMINAL -> lineup.findAny(model) != null
    }

    /** Why a session starts on [provider]'s pinned model: it is the first provider in the [where]. */
    private fun pinnedOf(provider: DoorProvider, where: String): String =
        "the pinned model of ${provider.key}, the first provider in the $where"
}
