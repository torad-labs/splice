// Owner-only door records are written atomically. Desktop and its launcher share a disk-backed record;
// process-local records stay in memory. An unreadable record starts empty and is reported in the log.
package splice.app.desktop.record

import kotlinx.serialization.KSerializer
import kotlinx.serialization.SerializationException
import kotlinx.serialization.json.Json
import splice.core.topology.TopologyFileLock
import splice.core.util.HandledFailures
import splice.core.util.LogSink
import splice.core.util.SafeFailureText
import splice.core.util.SecureFile
import java.io.IOException
import java.nio.file.Files
import java.nio.file.NoSuchFileException
import java.nio.file.Path

internal open class StateRecords<T>(
    private val file: Path,
    private val serializer: KSerializer<T>,
    private val empty: T,
    private val tag: String,
    private val log: LogSink,
    private val shared: Boolean = false,
) {
    private val json = Json {
        prettyPrint = true
        ignoreUnknownKeys = true
        explicitNulls = false
    }

    @Volatile
    private var current: T = if (shared) empty else read()

    fun get(): T = if (shared) read() else current

    /** [change] made to the record, written, then kept. Throws the disk's [IOException] with nothing changed. */
    @Synchronized
    fun update(change: RecordChange<T>): T {
        if (shared) {
            Files.createDirectories(file.toAbsolutePath().parent)
            return TopologyFileLock.held(file) { writeChange(read(), change) }
        }
        return writeChange(current, change)
    }

    private fun writeChange(before: T, change: RecordChange<T>): T {
        val next = change(before)
        if (next != before) SecureFile.writeAtomic0600(file, json.encodeToString(serializer, next))
        if (!shared) current = next
        return next
    }

    private fun read(): T {
        if (!Files.exists(file)) return empty
        return try {
            json.decodeFromString(serializer, Files.readString(file))
        } catch (failure: NoSuchFileException) {
            HandledFailures.record("desktop.records.read_vanished", failure, log)
            empty
        } catch (e: IOException) {
            unread(e)
        } catch (e: SerializationException) {
            unread(e)
        }
    }

    private fun unread(e: Exception): T {
        log("[$tag] ${file.fileName} could not be read, so it starts with no record: ${SafeFailureText.render(e)}\n")
        return empty
    }
}

/** One change to a record. */
internal fun interface RecordChange<T> {
    operator fun invoke(record: T): T
}
