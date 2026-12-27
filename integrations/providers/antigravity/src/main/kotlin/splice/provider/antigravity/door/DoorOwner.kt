package splice.provider.antigravity.door

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.runInterruptible
import splice.provider.antigravity.AcpConnection
import splice.storage.io.SecureFile
import java.nio.channels.FileChannel
import java.nio.file.LinkOption
import java.nio.file.Path
import java.nio.file.StandardOpenOption
import java.util.concurrent.ConcurrentHashMap

/** The lock is for the logical conversation, even before a native id exists. Never unlink a lock
 * file, since a replacing daemon must wait on the same inode. Don't open two descriptors for it
 * in one JVM either, since closing one can release all process locks on that file. */
internal class DoorOwner(private val root: Path?, private val io: CoroutineDispatcher) {
    private var unlock: Runnable? = null
    private var children = 0
    private var retired = false

    suspend fun acquire(key: String) {
        val directory = root?.resolve("owners") ?: return
        if (synchronized(this) { unlock != null || retired }) return
        val path = runInterruptible(io) {
            check(SecureFile.ownerOnlyDirectory(directory) == null) { "Cannot make a private agy owner directory" }
            directory.toRealPath().resolve(DoorDigests().of(listOf(key)) + ".lock")
        }
        val done = CompletableDeferred<Unit>()
        while (true) {
            val prior = owners.putIfAbsent(path, done) ?: break
            prior.await()
        }
        var file: FileChannel? = null
        val release = Runnable {
            try {
                file?.close()
            } finally {
                owners.remove(path, done)
                done.complete(Unit)
            }
            Unit
        }
        var acquired = false
        try {
            runInterruptible(io) {
                val channel = FileChannel.open(
                    path,
                    StandardOpenOption.WRITE,
                    StandardOpenOption.CREATE,
                    LinkOption.NOFOLLOW_LINKS,
                )
                file = channel
                channel.lock()
            }
            synchronized(this) {
                if (!retired) {
                    unlock = release
                    acquired = true
                }
            }
        } finally {
            if (!acquired) release.run()
        }
    }

    /** Close cannot pass a child launch, including a retry after keyring recovery. */
    fun start(make: DoorLaunch): AcpConnection? = synchronized(this) {
        if (retired) return null
        val child = make()
        children++
        child.afterExit {
            synchronized(this) {
                children--
                releaseIfDone()
            }
        }
        child
    }

    fun retire() = synchronized(this) {
        retired = true
        releaseIfDone()
    }

    private fun releaseIfDone() {
        if (retired && children == 0) {
            val release = unlock
            unlock = null
            release?.run()
        }
    }
}

internal fun interface DoorLaunch {
    operator fun invoke(): AcpConnection
}

private val owners = ConcurrentHashMap<Path, CompletableDeferred<Unit>>()
