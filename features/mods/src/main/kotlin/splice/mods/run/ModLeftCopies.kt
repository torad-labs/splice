package splice.mods.run

import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch
import splice.core.util.Cancellables
import splice.core.util.LogSink
import splice.core.util.SafeFailureText
import splice.mods.install.ModGenerations
import java.nio.file.Files

/** The private copies of folder mods that earlier daemons staged. A daemon deletes its own as each mod ends, so what
 *  is left once their mods are gone is from one that was killed. */
internal class ModLeftCopies(
    private val generations: ModGenerations,
    private val records: ModRunRecords,
    private val log: LogSink,
) {
    /** Call before this daemon stages or starts a mod: every copy and run found then is an earlier daemon's. The mods
     *  of one still handing over end after [recovered], which never completes while no mod is installed. */
    fun clear(scope: CoroutineScope, recovered: Job?) {
        Cancellables.runCatchingBestEffort {
            val copies = generations.all()
            if (copies.isEmpty()) return
            val runs = records.recorded()
            scope.launch {
                Cancellables.runCatchingBestEffort {
                    if (records.running(runs)) recovered?.join()
                    records.awaitEnd(runs)
                }.onSuccess { copies.filter(Files::exists).forEach(generations::delete) }.onFailure(::kept)
            }
        }.onFailure(::kept)
    }

    private fun kept(failure: Throwable) {
        val why = (failure as? ModStillRunning)?.explanation ?: SafeFailureText.render(failure)
        log("[mods] kept the folder mod copies of an earlier run until the next start: $why\n")
    }
}
