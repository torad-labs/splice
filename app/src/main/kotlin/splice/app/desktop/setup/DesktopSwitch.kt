// NEW: desktop-door (docs/specs/desktop-door.md, decisions 4, 6 and 8); desktop-full (docs/specs/desktop-full.md,
// df-app-on). What `splice desktop on`, `off` and `rotate-key` do.
//
// `on` sets Claude Desktop up itself, with nothing to paste: it puts splice's configuration in Desktop's 3P library
// (DesktopAppMode), pointing all of Desktop (Chat, Cowork and the Code tab) at the door as its gateway, with the
// desktop key from a credential helper Desktop runs, and opens the door. `--model` is Desktop's own default, the model
// it lists first and opens a new session on; the terminal's `claude` keeps its own. `on` refuses, changing nothing,
// when no provider is in the door, when `--model` is not in it, or when Desktop's library can't take splice's
// configuration; it names what it found. `off` takes out exactly what `on` put in and closes the door. Until Nov 21,
// 2026 `on` printed five variables for the person to paste into Desktop's environment store (the Code tab alone); a
// door opened that way is still answered until `on` or `off` replaces it.
//
// splice writes nothing into `~/.claude/settings.json`, which every terminal session hot-reloads, and changes nothing
// in the terminal's environment. What an older splice's `on` wrote into the settings file is taken out at each start,
// and by `on` and `off`.
//
// desktop-remote-door (docs/specs/door-network.md, decision 6): `on --door <address>` puts Claude (Splice) on another
// machine's door instead (RemoteDoorOn), and any other `on` puts it back on this machine's own.
package splice.app.desktop.setup

import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import splice.app.cli.share.ShareAddress
import splice.app.desktop.catalog.DesktopLineup
import splice.app.desktop.catalog.DesktopProviders
import splice.app.desktop.catalog.DoorCatalog
import splice.app.desktop.catalog.StartingModel
import splice.app.desktop.record.DesktopKey
import splice.app.desktop.record.DesktopRecords
import splice.client.desktop.DESKTOP_ENV_PLACE
import splice.client.desktop.DesktopEnvironment
import splice.core.util.Cancellables
import splice.core.util.LogSink
import splice.core.util.SafeFailureText
import splice.core.wire.HttpStatus

/** Whether the local `seatd` companion is installed for Claude Desktop Code-tab support. */
internal fun interface SeatdPresence {
    operator fun invoke(): Boolean
}

/** What one of the switch's acts ended in. */
internal sealed class DesktopAct {
    /** Done: [said] is what changed, in words, and [default] which model a session starts on and why it is that one. */
    data class Done(val said: String, val default: String? = null) : DesktopAct()

    /** Refused with nothing changed: [status], [reason] (which [why] says with that), and optional structured
     *  [code] and [remediation] for API callers. */
    data class Refused(
        val status: Int,
        val reason: String,
        val code: String? = null,
        val remediation: String? = null,
    ) : DesktopAct() {
        val why: String get() = "$reason; nothing was changed"
    }
}

internal class DesktopSwitch(
    private val providers: DesktopProviders,
    private val records: DesktopRecords,
    private val key: DesktopKey,
    /** The door's address, which splice's configuration gives Desktop. */
    val door: String,
    /** splice's configuration in Desktop's library, and the mode Desktop is in. */
    val app: DesktopAppMode,
    /** What an older splice's `on` wrote into `~/.claude/settings.json`, taken out. */
    private val settingsTidy: DesktopSettingsTidy,
    private val log: LogSink,
) {
    /** Whether `seatd` is installed; defaults to true for isolated unit tests and wired to SeatdInstaller in production. */
    internal var seatdInstalled: SeatdPresence = SeatdPresence { true }
    private val lock = Mutex()
    private val starting = StartingModel({ records.get().defaultModel }, picker = false)

    /** How another machine's door is asked before Claude (Splice) is put on it (`on --door`). */
    internal var remoteDoors: RemoteDoorAsk = SharedRemoteDoors()

    suspend fun on(
        model: String?,
        allowWithoutSeatd: Boolean = false,
        replaceDefault: Boolean = false,
    ): DesktopAct = lock.withLock {
        seatdMissing(allowWithoutSeatd)?.let { return@withLock it }
        val lineup = providers.lineup()
        val named = model?.let { picked(lineup, it) ?: it }
        refusal(lineup, named, replaceDefault)?.let { return@withLock it }
        val (chosen, why) = starting.of(lineup, named)
        chosen?.let { picked(lineup, it) } ?: return@withLock DesktopAct.Refused(HttpStatus.CONFLICT, NO_MODEL)
        val tidied = settingsTidy.tidied()
        // Every `on` without --door puts Desktop on this machine's own door, Claude (Splice) included.
        val said = if (replaceDefault) {
            val replaced = app.putIn(door)
            records.update { it.copy(on = true, defaultModel = chosen, replaced = null, remoteDoor = null) }
            app.publish(door, lineup, chosen)
            "Claude Desktop is set up on splice: all of it (Chat, Cowork and the Code tab) runs on the door " +
                "at $door, with nothing to paste.$replaced $REOPEN$tidied"
        } else {
            app.putInIsolated(door)
            records.update { it.copy(on = true, defaultModel = chosen, replaced = null, remoteDoor = null) }
            app.publish(door, lineup, chosen)
            "$ISOLATED_ON_SAID$tidied"
        }
        DesktopAct.Done(said, "$chosen ($why)")
    }

    /** desktop-remote-door: `on --door`, Claude (Splice) put on [remote], another machine's door (RemoteDoorOn). The
     *  regular Claude Desktop is never put on another machine: with [replaceDefault] it is refused, nothing changed. */
    suspend fun onRemote(
        remote: String,
        model: String?,
        allowWithoutSeatd: Boolean = false,
        replaceDefault: Boolean = false,
    ): DesktopAct = lock.withLock {
        seatdMissing(allowWithoutSeatd)?.let { return@withLock it }
        if (replaceDefault) return@withLock DesktopAct.Refused(HttpStatus.BAD_REQUEST, REMOTE_BESIDE_ONLY)
        // Read as `splice remote add` reads an address, whoever sent it: the command reads it so already.
        val address = ShareAddress().door(remote)
            ?: return@withLock DesktopAct.Refused(HttpStatus.BAD_REQUEST, "$remote $NOT_A_DOOR")
        val done = RemoteDoorOn(records, app, remoteDoors, door).on(address, model)
        if (done !is DesktopAct.Done) return@withLock done
        done.copy(said = "${done.said}${settingsTidy.tidied()}")
    }

    /** Why `on` is refused when `seatd` is missing and [allowWithoutSeatd] does not let it go on without it. */
    private fun seatdMissing(allowWithoutSeatd: Boolean): DesktopAct.Refused? =
        if (allowWithoutSeatd || seatdInstalled()) {
            null
        } else {
            DesktopAct.Refused(
                status = HttpStatus.CONFLICT,
                reason = SEATD_MISSING_REASON,
                code = SEATD_MISSING_CODE,
                remediation = SEATD_MISSING_REMEDIATION,
            )
        }

    /** The selector [model] stands for when it is the id Claude Desktop lists a model under (a Claude model's own id,
     *  or the name Claude's clients keep for another lab's): the person's own pick from Desktop's list, never dropped
     *  for not being spelled as a selector. Null when it is no id Desktop lists. */
    private fun picked(lineup: DesktopLineup, model: String): String? =
        lineup.findAny(model)?.second?.model
            ?: DoorCatalog(lineup).served.firstOrNull { it.desktopId == model }?.rows?.firstOrNull()?.model

    /** Why `on` must change nothing: no provider in the door, a `--model` not in it, or Desktop's library can't take
     *  splice's configuration. Null when it may go on. */
    private fun refusal(lineup: DesktopLineup, model: String?, replaceDefault: Boolean): DesktopAct? {
        if (lineup.models.isEmpty()) {
            val empty = noProviders(lineup)
            val next = if (empty) {
                "Connect a local provider with splice setup, or put Claude (Splice) on another machine's door with " +
                    "splice desktop on --door <address>."
            } else {
                "Check the provider details with splice status."
            }
            return DesktopAct.Refused(
                HttpStatus.CONFLICT,
                "no provider is in the door (${leftOut(lineup)}). $next",
                code = if (empty) "no_provider" else "no_models",
                remediation = next,
            )
        }
        val notServed = starting.refusal(lineup, model)
        val found = when {
            notServed != null -> HttpStatus.BAD_REQUEST to notServed
            else -> app.refusal(replaceDefault)?.let { HttpStatus.CONFLICT to it }
        }
        return found?.let { (status, why) -> DesktopAct.Refused(status, why) }
    }

    private fun noProviders(lineup: DesktopLineup): Boolean =
        lineup.leftOut.isEmpty() && lineup.providers.isEmpty() && lineup.desktopOnly.isEmpty()

    private fun leftOut(lineup: DesktopLineup): String =
        lineup.leftOut.joinToString("; ") { "${it.provider}: ${it.reason}" }.ifEmpty { "no models available" }

    /** The door closed, and what `on` put in Desktop's library taken out. A door an older splice opened through
     *  Desktop's environment store is closed too, and the variables to remove there are named: splice can't write that
     *  store. */
    suspend fun off(): DesktopAct = lock.withLock {
        val was = records.get().on
        val beside = app.hasBeside()
        val tidied = settingsTidy.tidied()
        val tookOut = app.takeOut(includeIsolated = beside)
        records.update { it.copy(on = false, replaced = null, remoteDoor = null) }
        val said = when {
            tookOut -> "Desktop is off: splice's configuration was taken out of Claude Desktop. $OFF_APP"
            was && beside -> OFF_SIDE_BY_SIDE
            was -> "$OFF_OLD $LEAVE ${DesktopEnvironment().names.joinToString()} in $DESKTOP_ENV_PLACE"
            else -> "Desktop is already off"
        }
        DesktopAct.Done("$said$tidied")
    }

    /** A new desktop key; the old one is refused from now on. Desktop's credential helper reads the new one. */
    suspend fun rotate(): DesktopAct = lock.withLock {
        key.replace()
        val record = records.get()
        val said = when {
            record.appLibrary != null -> ROTATED_APP
            record.on -> "$ROTATED; run `splice desktop on` to set Claude Desktop up with it"
            else -> ROTATED
        }
        DesktopAct.Done(said)
    }

    /** At each start, before the routes serve: what an older splice's `on` wrote into the settings file taken out,
     *  and splice's configuration in Desktop's library kept current (its helper laid again for this splice, and the
     *  door's address in it corrected), each said in the log. A file splice can't read or write is said in the log
     *  too, and the door still opens. */
    fun tidy() {
        settingsTidy.atStart()
        Cancellables.runCatchingCancellable { app.refreshed(door) }
            .onSuccess { if (it) log("[desktop] $REWRITTEN\n") }
            .onFailure { log("[desktop] $NOT_CURRENT: ${SafeFailureText.render(it)}\n") }
    }

    /** The model a Code tab session starts on in [lineup]: the one chosen the last time, or the pinned model of the
     *  first provider in the door; null when no provider is in the door. */
    fun defaultOf(lineup: DesktopLineup): String? = starting.of(lineup).first

    /** Updates or clears Claude Desktop's starting model, re-publishing Desktop's config when active. */
    suspend fun setDefaultModel(model: String?): DesktopAct = lock.withLock {
        val lineup = providers.lineup()
        if (model == null) {
            records.update { it.copy(defaultModel = null) }
            if (records.get().on) app.publish(door, lineup, defaultOf(lineup))
            return@withLock DesktopAct.Done("desktop starting model reset to default")
        }
        val named = picked(lineup, model) ?: model
        starting.refusal(lineup, named)?.let { return@withLock DesktopAct.Refused(HttpStatus.BAD_REQUEST, it) }
        val canonical = lineup.canonicalId(named)
        records.update { it.copy(defaultModel = canonical) }
        if (records.get().on) app.publish(door, lineup, canonical)
        val (chosen, why) = starting.of(lineup, canonical)
        DesktopAct.Done("desktop starting model set to $canonical", chosen?.let { "$it ($why)" } ?: why)
    }
}

// What `on` answers when the default it chose has left the door between two reads.
private const val NO_MODEL = "no model is in the door"

// How `off` tells the person to leave the door, before the variables' names.
private const val LEAVE = "To put the Code tab back on your own Claude login, remove"

// Desktop reads its configuration only at launch.
private const val REOPEN = "Quit and reopen Claude Desktop for it to take effect"

// What `off` says once splice's configuration is out of Desktop's library.
private const val OFF_APP = "Quit and reopen Claude Desktop: it opens on your claude.ai login again"

// What `rotate-key` says.
private const val ROTATED = "the desktop key was replaced and the old one is refused"
private const val ROTATED_APP = "$ROTATED; Claude Desktop's credential helper gives it the new key within five minutes"

// What a start says when it corrected the door's address in splice's configuration.
private const val REWRITTEN = "splice's configuration in Claude Desktop now names this door's address; quit and " +
    "reopen Claude Desktop to use it"

// What a start says when splice's configuration in Claude Desktop could not be kept current, before why.
private const val NOT_CURRENT = "Claude Desktop's configuration could not be kept current"

// What `off` says of a door an older splice opened through Desktop's environment variables.
private const val OFF_OLD = "Desktop is off: the door refuses the Code tab's turns."

// What default `splice desktop on` says once isolated Claude (Splice) gateway mode is configured.
private const val ISOLATED_ON_SAID =
    "Claude (Splice) gateway mode is on. Open Claude (Splice) in Applications (or `splice launch claude-desktop`); " +
        "your regular Claude Desktop stays untouched"

// Why `on --door` is refused beside --replace-default: another machine's door is for Claude (Splice) alone.
internal const val REMOTE_BESIDE_ONLY = "--door puts Claude (Splice) on another machine's door and leaves your " +
    "regular Claude Desktop as it is, so it does not go with --replace-default"

// Why an address `on --door` can't use is refused, after the address.
internal const val NOT_A_DOOR = "is not the address of a machine's door: name the machine, as in devbox.lan, " +
    "http://devbox.lan:3097 or http://devbox.lan:3097/door"

// What `off` says when the door was opened for isolated Claude (Splice) gateway mode.
private const val OFF_SIDE_BY_SIDE =
    "Desktop is off: the door is closed. Run `splice desktop on` (or `splice launch claude-desktop`) to reopen " +
        "Claude (Splice)"

internal const val SEATD_MISSING_CODE = "seatd_missing"
private const val SEATD_MISSING_REASON =
    "seatd is not installed; Claude Desktop needs seatd for Code-tab Gemini and live model switching"
private const val SEATD_MISSING_REMEDIATION =
    "Install seatd with `splice desktop on`, `splice setup --update`, or `POST /api/seatd/install`, " +
        "or pass {\"allow_without_seatd\": true} to enable Desktop without seatd"
