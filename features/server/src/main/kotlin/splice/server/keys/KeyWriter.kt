package splice.server.keys

import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.withContext
import splice.server.profile.ServerKey
import splice.storage.io.FileStateFile
import java.nio.file.Path

/** Each mutation is one non-suspending action on one IO lane. Disk and publication cannot interleave. */
internal class KeyWriter(file: Path, io: CoroutineDispatcher) {
    private val state = FileStateFile(file, KeyFile.serializer())
    private val lane = io.limitedParallelism(1)

    @Volatile
    var sealed = false
        private set

    fun read(): KeyState = (state.read() ?: KeyFile()).indexed()

    suspend inline operator fun <T> invoke(crossinline change: () -> T): T = withContext(lane) { change() }

    fun seal() {
        sealed = true
    }

    fun write(keys: Collection<ServerKey>) {
        check(!sealed) { "the key writer has retired" }
        state.write(KeyFile(keys.sortedBy { it.createdAt }))
    }
}
