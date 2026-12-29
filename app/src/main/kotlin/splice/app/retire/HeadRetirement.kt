// NEW: head-catalog (gw-retire). `splice claude retire` and `splice claude restore` on the daemon, which holds the
// heads, their live sessions and the lane `claude` is on. Retiring a head moves its command link and everything
// splice laid in its own Claude folder (HeadFolderLayout) into a dated backup (HeadBackup) and records it
// (CommandRetirements), so no install lays the link again and a launch of the command is refused saying how to come
// back. The head stays in splice.toml: its provider and login keep serving the Splice gateway, and its models stay in
// `claude`'s list under the same selectors. A head a live session runs on is refused, the sessions named, and nothing
// is stopped. The head `claude` runs on has no link or folder of its own: retiring it puts `claude` on the Splice
// gateway the way `splice claude door` does. Restoring puts back every entry exactly as it was, and refuses a head
// where a path changed since, naming it. Asked `--anyway`, retiring goes ahead under a live session, and restoring
// keeps what changed in the backup's folder first. Restoring moves no lane, as `claude` has the gateway alone to run
// on. Not HeadRemoval, which drops a head from splice.toml.
package splice.app.retire

import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.addJsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonArray
import splice.app.head.HeadRemovalFacts
import splice.client.HeadFolderLayout
import splice.core.topology.CLAUDE_COMMAND
import splice.core.util.SafeFailureText
import splice.desktop.lane.HEAD_LANE
import splice.launch.install.WrapperLinks
import splice.sessions.registry.SessionRecord
import splice.storage.config.StatePaths
import splice.storage.retired.CommandRetirement
import splice.storage.retired.CommandRetirements
import java.io.IOException
import java.nio.file.Path
import java.time.LocalDateTime

internal class HeadRetirement(
    private val heads: RetiringHeads,
    statePaths: StatePaths,
    private val facts: HeadRemovalFacts,
    private val links: WrapperLinks,
    private val lane: RetiringLane,
    private val home: Path,
) {
    private val lock = Mutex()
    private val records = CommandRetirements(statePaths.stateDir)
    private val backup = HeadBackup(statePaths.headBackupsDir)

    /** `splice claude retire <command|key>...`, or every head the install still has with `--all`. */
    suspend fun retire(ask: RetirementAsk): JsonObject = lock.withLock {
        val known = heads()
        val chosen = if (ask.all) {
            known.filter { records.of(it.key) == null }.map { it.key to it }
        } else {
            ask.names.map { it to find(known, it) }
        }
        val said = mutableListOf<String>()
        if (chosen.isEmpty()) said.add("no old command is left to retire: `claude` on the Splice gateway is the way")
        val ok = chosen.map { (name, head) ->
            if (head == null) said.add("no old command named `$name`")
            head != null && retireOne(head, ask.anyway, said)
        }.all { it }
        answer(ok, said)
    }

    /** `splice claude restore <command|key>...`, or every retired head with `--all`. */
    suspend fun restore(ask: RetirementAsk): JsonObject = lock.withLock {
        val known = heads()
        val chosen = if (ask.all) records.all().map { it.command to it } else ask.names.map { it to records.of(it) }
        val said = mutableListOf<String>()
        if (chosen.isEmpty()) said.add("no old command is retired")
        val ok = chosen.map { (name, record) ->
            when {
                record != null -> restoreOne(record, ask.anyway, said)
                find(known, name) != null -> true.also { said.add("`$name` is not retired: nothing to restore") }
                else -> false.also { said.add("no old command named `$name`") }
            }
        }.all { it }
        answer(ok, said)
    }

    /** What `splice claude check` reads of the daemon: the lane `claude` is on, and each launchable head with its
     *  command, its own folder, whether its launch starts on the Splice gateway, and whether it is retired. */
    fun launchFacts(): JsonObject = buildJsonObject {
        lane.lane()?.let { put("lane", it) }
        putJsonArray("heads") {
            heads().forEach { head ->
                addJsonObject {
                    put("key", head.key)
                    put("command", head.command)
                    put("folder", head.folder?.toString())
                    put("gateway", head.gateway)
                    put("retired", records.of(head.key) != null)
                }
            }
        }
    }

    private suspend fun retireOne(head: RetiringHead, anyway: Boolean, said: MutableList<String>): Boolean {
        val live = facts.runningOn(head.key)
        return when {
            records.of(head.key) != null -> true.also { said.add("`${head.command}` is already retired") }
            live.isNotEmpty() && !anyway -> false.also { said.add(liveRefusal(head, live)) }
            else -> retired(head, live, said)
        }
    }

    /** [head] backed up, removed and recorded; false once why it could not be is said, with nothing changed. */
    private suspend fun retired(head: RetiringHead, live: List<SessionRecord>, said: MutableList<String>): Boolean {
        val onLane = lane.lane().takeIf { head.command == CLAUDE_COMMAND }
        val contents = head.folder?.let { HeadFolderLayout.contents(it, home) }
        val plan = RetirePlan(
            head.folder,
            links.own(head.command),
            contents?.laid.orEmpty().map { it.path to it.kind },
            contents?.state,
        )
        val done = try {
            backup.retire(head.key, head.command, plan, onLane) { dir ->
                val at = LocalDateTime.now().toString()
                records.retire(CommandRetirement(head.key, head.command, head.selector, dir.toString(), at))
            }
        } catch (failure: IOException) {
            val why = SafeFailureText.render(failure)
            said.add("`${head.command}` is not retired: its backup could not be kept ($why); nothing of it changed")
            return false
        }
        said.add("retired `${head.command}`: its command and splice's settings are in the backup at ${done.backup}")
        if (onLane == HEAD_LANE) said.add(lane.toGateway())
        contents?.others?.forEach { said.add("left as it is, not splice's: $it") }
        done.changed.forEach { said.add("left as it is, written to while it was being retired: $it") }
        if (live.isNotEmpty()) said.add("still running, without splice's settings: ${named(live)}")
        done.stuck.forEach { said.add("$it could not be removed; the backup holds it too") }
        if (head.command != CLAUDE_COMMAND) said.add(modelsStay(head))
        return true
    }

    private suspend fun modelsStay(head: RetiringHead): String {
        val selectors = lane.selectors(head.provider)
        val pick = head.selector?.let { "/model $it" } ?: "/model"
        return if (selectors.isEmpty()) {
            "`${head.command}`'s models stay on the Splice gateway: run `claude` and type `$pick`"
        } else {
            "`${head.command}`'s models stay in `claude`'s list on the Splice gateway as " +
                "${selectors.joinToString(", ")}: run `claude` and type `$pick`"
        }
    }

    private fun liveRefusal(head: RetiringHead, live: List<SessionRecord>): String {
        return "`${head.command}` is not retired yet: a live session still runs on it (${named(live)}). Retiring it " +
            "takes splice's settings and hooks from under that session, which keeps running: " +
            "`splice claude retire ${head.command} --anyway` does it now"
    }

    private fun named(live: List<SessionRecord>): String =
        live.joinToString(", ") { listOfNotNull(it.sessionId, it.name).joinToString(" ") }

    private suspend fun restoreOne(record: CommandRetirement, anyway: Boolean, said: MutableList<String>): Boolean {
        val dir = Path.of(record.backup)
        val manifest = backup.manifest(dir)
        val changed = manifest?.let(backup::conflicts).orEmpty()
        val refusals = mutableListOf<String>()
        if (manifest == null) refusals.add("its backup at $dir cannot be read")
        if (!anyway) changed.mapTo(refusals) { "$it changed since it was retired" }
        manifest?.let { backup.damaged(dir, it) }.orEmpty()
            .mapTo(refusals) { "the backup's copy at $it is not what was retired" }
        refusals.forEach { said.add("`${record.command}` stays retired: $it") }
        if (changed.isNotEmpty() && !anyway) {
            said.add(
                "`splice claude restore ${record.command} --anyway` keeps what changed in the backup's folder and " +
                    "puts the retired files back; without --anyway your changes stay where they are",
            )
        }
        return manifest != null && refusals.isEmpty() && restored(record, dir, manifest, changed, said)
    }

    /** [record] put back from the backup at [dir]; false once why it could not be is said. */
    private suspend fun restored(
        record: CommandRetirement,
        dir: Path,
        manifest: BackupManifest,
        changed: List<String>,
        said: MutableList<String>,
    ): Boolean {
        try {
            if (changed.isNotEmpty()) {
                val aside = backup.setAside(dir, manifest, changed)
                said.add("what changed since is kept in $aside: ${changed.joinToString(", ")}")
            }
            backup.restore(dir, manifest)
        } catch (failure: IOException) {
            val why = SafeFailureText.render(failure)
            said.add("`${record.command}` stays retired: its backup could not be put back ($why)")
            return false
        }
        records.restored(record.key)
        said.add("restored `${record.command}` from its backup at $dir, which stays where it is")
        return true
    }

    private fun find(known: List<RetiringHead>, name: String): RetiringHead? =
        known.firstOrNull { it.key == name } ?: known.firstOrNull { it.command == name }

    private fun answer(ok: Boolean, said: List<String>): JsonObject = buildJsonObject {
        put("ok", ok)
        putJsonArray("said") { said.forEach { add(JsonPrimitive(it)) } }
    }
}
