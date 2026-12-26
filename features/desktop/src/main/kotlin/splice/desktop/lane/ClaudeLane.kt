// NEW: door-default (docs/specs/door-default.md, decisions 1, 3 and 4). The lane the terminal's `claude` runs on, and
// what `splice claude` and `splice claude door` do to it.
//
// With no choice made the lane is the door when splice.toml has no head whose command is `claude`, and the head when
// it has one, so an upgrade changes no lane. A choice is kept in the lane's record. `door` refuses a `--model` the door
// does not serve, changing nothing. The model a session starts on is Desktop's chain with the picker's step
// (StartingModel): the `--model` named now, or the one chosen the last time, or the pinned model of the first provider
// in the picker (a signed-in account's), or the pinned model of the first provider in the door.
// Decision 9: `door` on a machine whose `claude` still runs on an old head says that Claude's models stop running in
// `claude` until a Claude login (Claude Code's own or an added account) is available to the door.
package splice.desktop.lane

import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import splice.core.wire.HttpStatus
import splice.desktop.catalog.DesktopLineup
import splice.desktop.catalog.DesktopProviders
import splice.desktop.catalog.StartingFor
import splice.desktop.catalog.StartingModel
import splice.desktop.setup.DesktopAct
import splice.storage.config.FileHeldKey

/** Whether splice.toml has a head whose command is `claude`, read at each use. */
public fun interface ClaudeHeadHere {
    public operator fun invoke(): Boolean
}

public class ClaudeLane(
    private val records: ClaudeLaneRecords,
    /** The terminal's key, which the door opens to for `claude`'s sessions and no other caller's. */
    public val key: FileHeldKey,
    private val providers: DesktopProviders,
    /** The door's address, the one Desktop's Code tab is given too. */
    public val door: String,
    private val headHere: ClaudeHeadHere,
    /** splice's /login in the person's Claude folder, which `door` lays. */
    public val login: ClaudeLogin,
) {
    private val lock = Mutex()
    private val chain = StartingModel({ records.get().defaultModel }, StartingFor.TERMINAL)

    /** [DOOR_LANE] or [HEAD_LANE]: the person's choice, or with none the head when there is one to run on. */
    public fun lane(): String = records.lane(headHere)

    public fun onDoor(): Boolean = lane() == DOOR_LANE

    /** The lineup the door serves now. */
    public suspend fun lineup(): DesktopLineup = providers.lineup()

    /** The model a session starts on in [lineup], and which rule chose it (StartingModel, with the picker's step);
     *  null with no provider in the door. */
    public fun starting(lineup: DesktopLineup): Pair<String?, String> = chain.of(lineup)

    /** The window the terminal's sessions declare, fixed the first time it is asked for: the starting model's in
     *  [lineup], or [NO_HEAD_WINDOW] with no provider in the door. head-catalog: every session on the Splice gateway, in
     *  Claude Code's gateway mode, holds this window, since the launch sets CLAUDE_CODE_MAX_CONTEXT_TOKENS to it, and
     *  the gateway reports every count as a share of it. Seen on Claude Code 2.1.329, Nov 19, 2026: for a selector the
     *  variable is honoured (200000 held 200k, 400000 held 400k), and with it unset the session holds 1M, Claude Code's
     *  default for a model it does not know. */
    public fun window(lineup: DesktopLineup): Long = records.get().window ?: run {
        val found = starting(lineup).first?.let(lineup::findAny)
        val window = found?.let { (provider, model) -> provider.catalog.contextWindowFor(model.upstream) }
            ?: NO_HEAD_WINDOW
        records.update { it.copy(window = it.window ?: window) }.window ?: window
    }

    /** The window the terminal's sessions declared, or null before the first launch fixed one. */
    public fun declared(): Long? = records.get().window

    /** Why `splice claude door` refuses [model], or null when the door serves it (or none is named): asked before
     *  `claude` is linked, so a refused move changes nothing at all. */
    public suspend fun refusal(model: String?): DesktopAct.Refused? =
        chain.refusal(lineup(), model)?.let { DesktopAct.Refused(HttpStatus.BAD_REQUEST, it) }

    /** `splice claude door [--model]`. */
    public suspend fun toDoor(model: String?): DesktopAct = lock.withLock {
        val lineup = lineup()
        val named = model?.let { resolveDoorModel(lineup, it) ?: it }
        chain.refusal(lineup, named)?.let { return@withLock DesktopAct.Refused(HttpStatus.BAD_REQUEST, it) }
        val canonical = named?.let(lineup::canonicalId)
        val was = lane()
        records.update { it.copy(lane = DOOR_LANE, defaultModel = canonical ?: it.defaultModel) }
        window(lineup)
        val (chosen, why) = chain.of(lineup, canonical)
        val said = if (was == DOOR_LANE) "claude is on the door" else "claude is on the door now"
        // decision 9: a person whose `claude` ran Claude on its head is told the cost while the door has no Claude
        // login to serve its models on
        val cost = CLAUDE_LEFT_BEHIND.takeIf { headHere() && lineup.leftOut.any { it.forwardsClientAuth } }
        val moved = listOfNotNull("$said at $door: a new `claude` session runs there", cost, login.laid())
        DesktopAct.Done(moved.joinToString("; "), chosen?.let { "$it ($why)" } ?: why)
    }

    /** Updates or clears the terminal `claude` starting model without switching lanes. */
    public suspend fun setDefaultModel(model: String?): DesktopAct = lock.withLock {
        if (model == null) {
            records.update { it.copy(defaultModel = null) }
            return@withLock DesktopAct.Done("terminal starting model reset to default")
        }
        val lineup = lineup()
        val resolved = resolveDoorModel(lineup, model) ?: model
        chain.refusal(lineup, resolved)?.let { return@withLock DesktopAct.Refused(HttpStatus.BAD_REQUEST, it) }
        val canonical = lineup.canonicalId(resolved)
        records.update { it.copy(defaultModel = canonical) }
        window(lineup)
        val (chosen, why) = chain.of(lineup, canonical)
        DesktopAct.Done("terminal starting model set to $canonical", chosen?.let { "$it ($why)" } ?: why)
    }

    private fun resolveDoorModel(lineup: DesktopLineup, model: String): String? =
        lineup.findAny(model)?.second?.model
}

/** What `splice claude door` adds on a machine whose `claude` still runs Claude's models on an old head (decision 9). */
private const val CLAUDE_LEFT_BEHIND = "Claude's models no longer run in claude, since the door has no Claude " +
    "login to use; sign in with Claude Code (`claude`) or add an account with `splice console`"

/** The window a session declares with no provider in the door: Claude Code's own, until one is there to name it. */
private const val NO_HEAD_WINDOW = 200_000L
