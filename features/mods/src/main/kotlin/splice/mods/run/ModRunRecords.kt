package splice.mods.run

import kotlinx.coroutines.withTimeoutOrNull
import splice.core.util.LogSink
import splice.upstream.codemode.ProcessWaiter
import java.io.IOException
import java.nio.file.Path

// why: a copy that handed over answers the calls it has first, each within 12 s, and its guardian takes 5 s more.
private const val MOD_GUARDED_GRACE_MS = 18_000L
private const val MOD_UNGUARDED_GRACE_MS = 6000L // why: nothing is left to end this group, so say so soon
private const val MOD_START_TURN_MS = 5000L // why: a stuck launch cannot prevent the successor from responding
private const val MOD_GROUP_SETTLE_MS = 100L // why: avoid spinning on the OS process table during retirement

internal class ModRunRecords(modsDir: Path, log: LogSink) {
    private val files = ModRunFiles(modsDir)
    private val locks = ModStartLocks(files.directory)
    private val ownership = ModGroupOwnership(ModProcessTable(log = log))
    private val waiter = ProcessWaiter()

    val supported: Boolean get() = ownership.supported

    fun turn(name: String): ModStartTurn =
        locks.acquire(name, MOD_START_TURN_MS) ?: throw IOException("another start of mod $name is in progress")

    // Only a supervised replacement can overlap, and only its own still-live predecessor.
    // Keep both guardians recoverable under the same cross-daemon start lock.
    private fun slots(name: String) = listOf(name, "$name.next")

    suspend fun awaitGone(name: String, replacing: ModIdentity?) {
        for (slot in slots(name)) {
            val old = files.read(slot) ?: continue
            if (old.guardian != replacing || !ModProcessIdentity.matches(old.guardian)) waitFor(old)
        }
    }

    /** The runs earlier daemons recorded, when read before this one starts a mod. */
    fun recorded(): List<ModRunOwner> = files.names().mapNotNull(files::read)

    fun running(runs: List<ModRunOwner>): Boolean = runs.any { ownership.stillRunning(it) != null }

    suspend fun awaitEnd(runs: List<ModRunOwner>) = runs.forEach { waitFor(it) }

    private suspend fun waitFor(old: ModRunOwner) {
        var pid = ownership.stillRunning(old) ?: return
        // Before the Bun guardian, the process in the record led its own group: nobody ends that one either.
        val guarded = old.guardian != old.group && ModProcessIdentity.matches(old.guardian)
        val cleared = withTimeoutOrNull(if (guarded) MOD_GUARDED_GRACE_MS else MOD_UNGUARDED_GRACE_MS) {
            while (true) {
                waiter.wait(MOD_GROUP_SETTLE_MS)
                pid = ownership.stillRunning(old) ?: break
            }
            true
        }
        if (cleared == null) throw ModStillRunning(pid)
    }

    fun available(name: String, replacing: ModIdentity?): String {
        val free = slots(name).filter { slot ->
            val old = files.read(slot) ?: return@filter true
            if (old.guardian == replacing && ModProcessIdentity.matches(old.guardian)) return@filter false
            ownership.stillRunning(old)?.let { throw ModStillRunning(it) }
            true
        }
        return free.first()
    }

    fun begin(name: String, slot: String, guardian: ModIdentity): ModRunAdmission {
        files.write(slot, ModRunOwner(guardian))
        return ModRunAdmission(this, name, slot, guardian)
    }

    fun admit(name: String, slot: String, guardian: ModIdentity, host: Long) {
        turn(name).use {
            check(files.read(slot)?.guardian == guardian) { "the mod launch no longer owns its run record" }
            val group = ModProcessIdentity.of(host) ?: throw IOException("the new Bun host could not be identified")
            files.write(slot, ModRunOwner(guardian, group))
        }
    }
}

internal class ModStillRunning(pid: Long) : IOException() {
    val explanation = "an earlier copy of this mod is still running (PID $pid); stop it before enabling this mod"
}

internal class ModRunAdmission(
    private val records: ModRunRecords,
    private val name: String,
    private val slot: String,
    val guardian: ModIdentity,
) {
    fun host(pid: Long) = records.admit(name, slot, guardian, pid)
}
